package com.stradaos.launcher;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;

/**
 * Pantallas Microntek MTCB/MTCC (android.microntek.mtcser + com.microntek.bluetooth).
 *
 * En los módulos Bluetooth «genéricos» de estas radios el servicio no lee la canción del celular
 * (BTServiceInf no tiene título ni artista, y la app de fábrica solo muestra botones). Lo único que
 * se sabe es si el celular está conectado (connect_state) y si el audio A2DP está conectado
 * (connect_avstate), por el aviso com.microntek.bt.report y por el servicio BTSerialService.
 * Con eso StradaOS muestra una tarjeta estándar «Audio Bluetooth» con el nombre del celular.
 */
final class Mtc {
    static final String PKG = "android.microntek.mtcser";
    static final String SERVICE = "android.microntek.mtcser.BTSerialService";
    static final String REPORT = "com.microntek.bt.report";
    private static final String DESCRIPTOR = "android.microntek.mtcser.BTServiceInf";
    private static final int T_GET_BT_STATE = 2, T_GET_AV_STATE = 3, T_GET_NOW_DEV_NAME = 8;

    interface Listener { void onMtc(int btState, int avState, String devName); }

    private static Context ctx;
    private static Listener listener;
    private static boolean bound;
    private static final Handler ui = new Handler(Looper.getMainLooper());

    private Mtc() { }

    /** ¿Es una pantalla Microntek con su servicio Bluetooth? */
    static boolean check(Context c) {
        try { c.getPackageManager().getPackageInfo(PKG, 0); present = true; }
        catch (Throwable e) { present = false; }
        return present;
    }

    /** Se conecta al servicio de fábrica para leer el estado al arrancar (los avisos solo llegan al cambiar). */
    static void start(Context c, Listener l) {
        ctx = c.getApplicationContext();
        listener = l;
        if (bound) return;
        try {
            Intent i = new Intent();
            i.setComponent(new ComponentName(PKG, SERVICE));
            bound = ctx.bindService(i, conn, Context.BIND_AUTO_CREATE);
        } catch (Throwable ignored) { bound = false; }
    }

    static void stop() {
        if (bound && ctx != null) { try { ctx.unbindService(conn); } catch (Throwable ignored) { } }
        bound = false;
        listener = null;
    }

    private static final ServiceConnection conn = new ServiceConnection() {
        public void onServiceConnected(ComponentName n, final IBinder b) {
            new Thread(new Runnable() { public void run() {
                final int bt = readByte(b, T_GET_BT_STATE);
                final int av = readByte(b, T_GET_AV_STATE);
                final String name = readString(b, T_GET_NOW_DEV_NAME);
                ui.post(new Runnable() { public void run() {
                    Listener l = listener;
                    if (l != null && bt >= 0) l.onMtc(bt, av, name);
                }});
            }}, "StradaMtc").start();
        }
        public void onServiceDisconnected(ComponentName n) { }
    };

    private static int readByte(IBinder b, int code) {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESCRIPTOR);
            b.transact(code, d, r, 0);
            r.readException();
            return r.readByte();
        } catch (Throwable e) { return -1; }
        finally { r.recycle(); d.recycle(); }
    }

    private static String readString(IBinder b, int code) {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(DESCRIPTOR);
            b.transact(code, d, r, 0);
            r.readException();
            String s = r.readString();
            return s == null || s.trim().length() == 0 ? null : s.trim();
        } catch (Throwable e) { return null; }
        finally { r.recycle(); d.recycle(); }
    }

    /** Último estado conocido (aviso o servicio): celular conectado y audio A2DP conectado. */
    static volatile int btState = -1, avState = -1;
    static volatile boolean present;

    static boolean audioConnected() { return present && btState > 0 && avState > 0; }

    /**
     * Play/pausa (0), siguiente (1) o anterior (-1) al módulo Bluetooth. Son los avisos del widget del launcher de
     * fábrica: BTSerialService los escucha (receptor d) y los manda al módulo; no atiende las teclas multimedia de Android.
     * Ojo: «siguiente» es com.microntek.widget.next (sin «bt»), así está en el servicio.
     */
    static boolean command(Context c, int which) {
        if (!present) return false;
        String a = which > 0 ? "com.microntek.widget.next"
                : which < 0 ? "com.microntek.widget.btprev" : "com.microntek.widget.btplaypause";
        try {
            // Devuelve el canal de audio al Bluetooth (si otra app de música lo tomó): BTSerialService atiende
            // net.easyconn.a2dp.acquire con av_channel_enter=gsm_bt, lo mismo que hace al reconectar el celular.
            c.sendBroadcast(new Intent("net.easyconn.a2dp.acquire"));
            c.sendBroadcast(new Intent(a));
            return true;
        } catch (Throwable e) { return false; }
    }

    /**
     * Pausa / reproduce explícitos (no alternan): BTSerialService los atiende con su propio estado de reproducción, así
     * que pausar con la música ya en pausa (o reproducir sonando) no hace nada.
     */
    static void pause(Context c) { send(c, "com.microntek.widget.btpause"); }

    static void play(Context c) { send(c, "com.microntek.widget.btplay"); }

    private static void send(Context c, String action) {
        if (!present) return;
        try { c.sendBroadcast(new Intent(action)); } catch (Throwable ignored) { }
    }

    /** Número del aviso (puede venir como int o byte). */
    static int intOf(Object o) {
        return o instanceof Number ? ((Number) o).intValue() : -1;
    }

    private static Bitmap art;

    /** Carátula estándar: degradado con una nota musical. */
    static synchronized Bitmap art() {
        if (art != null) return art;
        int s = 256;
        Bitmap bm = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bm);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0, 0, s, s, 0xFF2B5876, 0xFF4E4376, Shader.TileMode.CLAMP));
        c.drawRoundRect(new RectF(0, 0, s, s), 28, 28, p);
        p.setShader(null);
        p.setColor(0x26FFFFFF);
        c.drawCircle(s * 0.5f, s * 0.5f, s * 0.36f, p);
        p.setColor(0xF2FFFFFF);
        // dos notas unidas (♫)
        c.drawOval(new RectF(70, 160, 118, 196), p);
        c.drawOval(new RectF(150, 142, 198, 178), p);
        c.drawRect(108, 78, 118, 180, p);
        c.drawRect(188, 60, 198, 162, p);
        Path beam = new Path();
        beam.moveTo(108, 78); beam.lineTo(198, 60); beam.lineTo(198, 84); beam.lineTo(108, 102); beam.close();
        c.drawPath(beam, p);
        art = bm;
        return art;
    }
}
