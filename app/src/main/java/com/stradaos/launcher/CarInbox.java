package com.stradaos.launcher;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.Charset;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Locale;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * «Enviar al carro»: recibe destinos de la app «Send to car» del celular por la red Wi-Fi local (UDP 47331).
 *
 * Celular → pantalla (difusión), líneas unidas con '\n':
 *   SOSN, 1, tipo, lat, lon, nombre, búsqueda, nonce, hmac
 *   tipo: "p" punto (lat/lon), "q" buscar en el carro (búsqueda), "t" probar el emparejamiento.
 *   hmac = HMAC-SHA256 con el código de emparejamiento como llave, sobre todas las líneas anteriores, en hex minúscula.
 * Pantalla → celular (respuesta a la dirección y puerto de origen): SOSN, 1, OK, nonce, hmac(«SOSN\n1\nOK\n» + nonce)
 *
 * No usa la hora (el reloj de estas pantallas suele estar mal): los nonce recientes se recuerdan para no repetir.
 * Las mismas reglas están en la app del celular (Protocol.java); hay que mantener las dos iguales.
 */
final class CarInbox {
    static final int PORT = 47331;
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String CODE_CHARS = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";

    static final class Dest {
        final String kind, name, query;
        final double lat, lon;

        Dest(String kind, double lat, double lon, String name, String query) {
            this.kind = kind; this.lat = lat; this.lon = lon; this.name = name; this.query = query;
        }
    }

    interface Listener { void onDest(Dest d); }

    private static volatile Thread thread;
    private static volatile DatagramSocket socket;
    private static WifiManager.MulticastLock lock;
    private static final Handler ui = new Handler(Looper.getMainLooper());

    private CarInbox() { }

    /** Código nuevo de 6 caracteres (sin letras que se confunden: I, L, O, 0, 1). */
    static String newCode() {
        SecureRandom r = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6; i++) sb.append(CODE_CHARS.charAt(r.nextInt(CODE_CHARS.length())));
        return sb.toString();
    }

    static String norm(String code) {
        return code == null ? "" : code.replaceAll("[^A-Za-z0-9]", "").toUpperCase(Locale.US);
    }

    static synchronized boolean running() { return thread != null; }

    /** Empieza a escuchar (si ya escucha, solo cambia el código). */
    static synchronized void start(Context c, final String code, final Listener l) {
        currentCode = norm(code);
        listener = l;
        if (thread != null) return;
        try {
            WifiManager wm = (WifiManager) c.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null) { lock = wm.createMulticastLock("StradaOS Send to car"); lock.setReferenceCounted(false); lock.acquire(); }
        } catch (Throwable ignored) { }
        Thread t = new Thread(new Runnable() { public void run() { loop(); } }, "StradaCarInbox");
        t.setDaemon(true);
        thread = t;
        t.start();
    }

    static synchronized void stop() {
        Thread t = thread;
        thread = null;
        DatagramSocket s = socket;
        socket = null;
        if (s != null) s.close();
        if (t != null) t.interrupt();
        if (lock != null) { try { lock.release(); } catch (Throwable ignored) { } lock = null; }
        listener = null;
    }

    private static volatile String currentCode = "";
    private static volatile Listener listener;
    private static final ArrayDeque<String> seen = new ArrayDeque<>();

    private static void loop() {
        byte[] buf = new byte[2048];
        while (thread == Thread.currentThread()) {
            DatagramSocket s = null;
            try {
                s = new DatagramSocket(null);
                s.setReuseAddress(true);
                s.setBroadcast(true);
                s.bind(new InetSocketAddress(PORT));
                socket = s;
                while (thread == Thread.currentThread()) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    s.receive(p);
                    handle(s, p);
                }
            } catch (Throwable e) {
                if (s != null) s.close();
                if (thread != Thread.currentThread()) return;
                try { Thread.sleep(3000); } catch (InterruptedException ie) { return; }   // la red cambió: reintenta
            }
        }
    }

    private static void handle(DatagramSocket s, DatagramPacket p) {
        String code = currentCode;
        if (code.length() == 0) return;
        String msg = new String(p.getData(), 0, p.getLength(), UTF8);
        String[] f = msg.split("\n", -1);
        if (f.length != 9 || !"SOSN".equals(f[0]) || !"1".equals(f[1])) return;
        String body = msg.substring(0, msg.lastIndexOf('\n'));
        if (!hmac(code, body).equals(f[8])) return;          // otro código: no es para esta pantalla
        String nonce = f[7];
        boolean repeat;
        synchronized (seen) {
            repeat = seen.contains(nonce);
            if (!repeat) { seen.addLast(nonce); while (seen.size() > 64) seen.removeFirst(); }
        }
        // responde siempre (también a repeticiones: el celular reintenta si se perdió la respuesta)
        try {
            byte[] ok = ("SOSN\n1\nOK\n" + nonce + "\n" + hmac(code, "SOSN\n1\nOK\n" + nonce)).getBytes(UTF8);
            s.send(new DatagramPacket(ok, ok.length, p.getAddress(), p.getPort()));
        } catch (Throwable ignored) { }
        if (repeat || "t".equals(f[2])) return;
        double lat = num(f[3]), lon = num(f[4]);
        final Dest d;
        if ("p".equals(f[2]) && !Double.isNaN(lat) && !Double.isNaN(lon) && Math.abs(lat) <= 90 && Math.abs(lon) <= 180) {
            d = new Dest("p", lat, lon, f[5].trim(), "");
        } else if ("q".equals(f[2]) && f[6].trim().length() > 0) {
            d = new Dest("q", Double.NaN, Double.NaN, "", f[6].trim());
        } else {
            return;
        }
        ui.post(new Runnable() { public void run() {
            Listener l = listener;
            if (l != null) l.onDest(d);
        }});
    }

    private static double num(String s) {
        try { return s == null || s.length() == 0 ? Double.NaN : Double.parseDouble(s); } catch (NumberFormatException e) { return Double.NaN; }
    }

    static String hmac(String code, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(norm(code).getBytes(UTF8), "HmacSHA256"));
            byte[] h = mac.doFinal(body.getBytes(UTF8));
            StringBuilder sb = new StringBuilder(h.length * 2);
            for (byte x : h) sb.append(String.format(Locale.US, "%02x", x & 0xff));
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }
}
