package com.stradaos.launcher;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

/**
 * Pista en reproducción.
 * 1) Pantalla de control remoto del sistema (API oculta de Android 4.0–4.3): Open Headunit, PlayerPro, etc.
 * 2) Avisos (broadcasts) de reproductores comunes y de apps Bluetooth de radios Android.
 */
public class NowPlaying {

    public static class Track {
        public String title, artist, album, source;
        public Boolean playing;          // null = desconocido
        public long durationMs = -1;     // -1 = desconocido
        public long positionMs = -1;     // -1 = desconocido
        public Bitmap art;
        public boolean artSet;           // true si este aviso trae carátula (o la borra)
        public boolean clear;            // no hay nada sonando
        public String origin = "bc";     // rcc = control remoto del sistema, bt = Bluetooth, unit = apps del equipo, bc = reproductores
        public boolean polled;           // leído al servicio Bluetooth (no aviso del celular): su play/pausa es local, no del A2DP real
    }

    public interface Listener { void onTrack(Track t); }

    static final String[] ACTIONS = {
        // reproductores
        "com.android.music.metachanged", "com.android.music.playstatechanged",
        "com.android.music.playbackcomplete", "com.android.music.queuechanged",
        "com.spotify.music.metadatachanged", "com.spotify.music.playbackstatechanged",
        "com.tbig.playerpro.metachanged", "com.tbig.playerpro.playstatechanged",
        "com.maxmpz.audioplayer.TRACK_CHANGED", "com.maxmpz.audioplayer.STATUS_CHANGED",
        "com.htc.music.metachanged", "com.htc.music.playstatechanged",
        "com.sec.android.app.music.metachanged", "com.miui.player.metachanged",
        "com.andrew.apollo.metachanged", "com.andrew.apollo.playstatechanged",
        "com.jrtstudio.AnotherMusicPlayer.metachanged", "com.jrtstudio.music.metachanged",
        "com.doubleTwist.androidPlayer.metachanged", "com.real.IMP.metachanged",
        "com.amazon.mp3.metachanged", "fm.last.android.metachanged",
        "deezer.android.app.metachanged", "com.lge.music.metachanged",
        "com.sonyericsson.music.metachanged", "com.rdio.android.metachanged",
        "com.samsung.sec.android.MusicPlayer.metachanged", "com.nullsoft.winamp.metachanged",
        "org.videolan.vlc.metachanged",
        // Bluetooth (AVRCP) de Android y de radios chinas conocidas
        "android.bluetooth.avrcp-controller.profile.action.TRACK_EVENT",
        "com.android.bluetooth.a2dpsink.action.METADATA_CHANGED",
        "com.android.music.bluetooth.metachanged",
        "com.microntek.music.report", "com.microntek.bt.report",
        "com.syu.bt.music.id3", "com.syu.ms.bt.id3",
        "com.goodocom.gocsdk.music.info", "com.goodocom.gocsdk.action.MUSIC_INFO",
        "com.ts.bt.music.info", "com.fyt.bt.music.id3",
        "com.autochips.bluetooth.MUSIC_INFO", "com.autochips.bt.music.id3",
        "com.nwd.action.ACTION_BT_MUSIC_ID3",
    };

    // ── Bluetooth de esta pantalla (Autochips AC8227 / apps Clinkway "com.clw") ──
    static final String AVRCP = "com.autochips.bluetooth.avrcpct.AvrcpCtPlayerUtility.";
    static final String AVRCP_MEDIA = AVRCP + "action.ACTION_MEDIA_DATA_UPDATE";
    static final String AVRCP_PLAYBACK = AVRCP + "action.ACTION_PLAYBACK_DATA_UPDATE";
    static final String CLW_INFO = "com.clw.intent.MEDIA_INFO";
    static final String CLW_STATE = "com.clw.intent.MEDIA_PLAY_STATE";
    static final String CLW_TIME = "com.clw.intent.MEDIA_PLAY_TIME_INFO";
    static final String CLW_IMAGE = "com.clw.intent.MEDIA_PLAY_IMAGE_INFO";

    private final Context ctx;
    private final Listener listener;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Object display;
    private boolean registered;
    private String lastSource;
    private Bundle lastMeta;
    private String btTitle, btArtist;

    public NowPlaying(Context c, Listener l) {
        ctx = c.getApplicationContext();
        listener = l;
    }

    public void start() {
        IntentFilter f = new IntentFilter();
        for (String a : ACTIONS) f.addAction(a);
        for (String a : new String[]{AVRCP_MEDIA, AVRCP_PLAYBACK, CLW_INFO, CLW_STATE, CLW_TIME, CLW_IMAGE}) f.addAction(a);
        String[] extra = ctx.getSharedPreferences("launcher", 0).getString("extra_actions", "").split("[,\\s]+");
        for (String a : extra) if (a.trim().length() > 3) f.addAction(a.trim());
        // 2.47: pantallas TW / Topway (com.tw.bt): la canción solo llega si se le pide (ver Tw)
        f.addAction(Tw.SEND_ID3);
        boolean tw = Tw.check(ctx);
        if (tw) f.addAction(Tw.BT_CONNECTED);
        // Versión Play (targetSdk 36): desde Android 14 hay que decir que el receptor escucha a otras apps (los avisos
        // de música de la radio y de los reproductores no son del sistema); sin eso Android no lo registra
        try {
            if (Canal.PLAY && android.os.Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(receiver, f, 2 /* RECEIVER_EXPORTED */);
            else ctx.registerReceiver(receiver, f);
            registered = true;
        } catch (Throwable ignored) { }
        registerDisplay();
        if (tw) {
            Tw.bind(ctx);
            ui.removeCallbacks(twAsk);
            ui.postDelayed(twAsk, 1500);
        }
        // 2.49 (#128, #127): pantallas FYT (com.syu.bt): la canción del Bluetooth por com.syu.ms (ver FytBt)
        active = this;
        if (FytBt.check(ctx)) FytBt.start(ctx, new FytBt.Listener() { public void onFytBt() { handleFytBt(); } });
        // Microntek MTCB/MTCC: el módulo no da la canción; se muestra una tarjeta estándar (ver Mtc)
        if (Mtc.check(ctx)) Mtc.start(ctx, new Mtc.Listener() { public void onMtc(int bt, int av, String name) { handleMtc(bt, av, name); } });
    }

    // ── pantallas Microntek (android.microntek.mtcser) ──
    private boolean mtcShown;
    private String mtcName;

    /** Vuelve a mostrar la tarjeta Bluetooth (p. ej. unos segundos después de pausar la app de música); la llama Main. */
    void mtcCard() {
        if (Mtc.audioConnected()) showMtcCard();
    }

    private void showMtcCard() {
        Track t = new Track();
        t.origin = "bt";
        t.source = "Bluetooth";
        t.title = I18n.t("Audio Bluetooth");
        t.artist = mtcName != null ? mtcName : I18n.t("Desde tu celular");
        t.art = Mtc.art();
        t.artSet = true;
        mtcShown = true;
        emit(t);
    }

    /** Celular conectado con audio A2DP → tarjeta «Audio Bluetooth» con el nombre del celular y carátula estándar. */
    private void handleMtc(int bt, int av, String name) {
        if (name != null) mtcName = name;
        Mtc.btState = bt;
        Mtc.avState = av;
        boolean on = bt > 0 && av > 0;
        if (on) {
            if (!mtcShown && (btTitle != null || btArtist != null)) return;   // ya hay canción real del Bluetooth
            showMtcCard();
        } else if (mtcShown) {
            mtcShown = false;
            Track t = new Track();
            t.origin = "bt";
            t.source = "Bluetooth";
            t.clear = true;
            t.playing = false;
            emit(t);
        }
    }

    /** 2.49: el NowPlaying que está escuchando (para FytMusicService). */
    static volatile NowPlaying active;
    private boolean fytShown;

    /** Bluetooth FYT: título/artista/tiempos/estado de com.syu.bt (ver FytBt). */
    private void handleFytBt() {
        Track t = new Track();
        t.origin = "bt";
        t.source = "Bluetooth";
        if (!FytBt.hasSong()) {
            if (!fytShown) return;
            fytShown = false;
            btTitle = null; btArtist = null;
            t.clear = true;
            t.playing = false;
            emit(t);
            return;
        }
        fytShown = true;
        t.title = FytBt.title;
        t.artist = FytBt.artist;
        t.album = FytBt.album;
        btTitle = t.title; btArtist = t.artist;
        if (FytBt.durMs > 0) t.durationMs = FytBt.durMs;
        if (FytBt.posMs >= 0) t.positionMs = FytBt.posMs;
        if (FytBt.playState >= 0) t.playing = FytBt.playState == 1;
        emit(t);
    }

    /** 2.49 r3: la canción del Bluetooth FYT llegó por el servicio del launcher (FytMusicService). */
    static void fytBtChanged() {
        NowPlaying n = active;
        if (n != null) n.handleFytBt();
    }

    /** 2.49: música USB/tarjeta de las FYT (com.syu.music → FytMusicService, acción com.fyt.launcher.music). */
    static void fromFytMusic(Bundle x) {
        NowPlaying n = active;
        if (n == null || x == null) return;
        Track t = new Track();
        t.origin = "unit";
        t.source = "Equipo";
        t.title = str(x, "title");
        t.artist = str(x, "play_artist");
        t.album = str(x, "play_album");
        if (t.title == null) {
            String path = str(x, "play_path");
            if (path != null) { int k = path.lastIndexOf('/'); t.title = k >= 0 ? path.substring(k + 1) : path; }
        }
        long cur = num(x, "play_cur"), tot = num(x, "play_total");
        if (tot > 0) t.durationMs = tot;
        if (cur >= 0) t.positionMs = cur;
        if (x.containsKey("play_state")) t.playing = x.getBoolean("play_state", false);
        if (t.title == null && t.artist == null) { if (Boolean.FALSE.equals(t.playing)) { t.clear = true; } else return; }
        fytMusicGot++;
        fytMusicAt = android.os.SystemClock.elapsedRealtime();
        fytMusicLast = "«" + t.title + "» — " + t.artist + (t.playing == null ? "" : t.playing ? " · sonando" : " · en pausa");
        n.emit(t);
    }

    static volatile int fytMusicGot;
    static volatile long fytMusicAt;
    static volatile String fytMusicLast = "ninguno";

    /** Pide la canción a com.tw.bt al arrancar y cada 90 s (si su proceso se reinicia, deja de avisar). */
    private final Runnable twAsk = new Runnable() { public void run() {
        Tw.ask(ctx);
        ui.removeCallbacks(this);
        if (registered) ui.postDelayed(this, 90000);
    }};

    public void stop() {
        if (active == this) active = null;
        FytBt.stop();
        Mtc.stop();
        ui.removeCallbacks(twAsk);
        ui.removeCallbacks(twPause);
        if (registered) { try { ctx.unregisterReceiver(receiver); } catch (Throwable ignored) { } registered = false; }
        unregisterDisplay();
    }

    // ── avisos de reproductores ──
    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        public void onReceive(Context c, Intent i) {
            try {
                if (Tw.BT_CONNECTED.equals(i.getAction())) { handleVendor(Tw.BT_CONNECTED, null); return; }   // sin extras
                Bundle x = i.getExtras();
                if (x == null) return;
                String a = i.getAction();
                if (handleVendor(a, x)) return;
                if (AvrcpMeta.ACTION.equals(a) && android.os.Build.VERSION.SDK_INT >= 21 && handleAvrcp(x)) return;
                Track t = new Track();
                t.title = str(x, "track", "title", "song", "name", "com.maxmpz.audioplayer.TRACK", "id3_title", "music_title", "TITLE");
                t.artist = str(x, "artist", "singer", "id3_artist", "music_artist", "ARTIST");
                t.album = str(x, "album", "id3_album", "music_album", "ALBUM");
                if (x.containsKey("playing")) t.playing = bool(x.get("playing"));
                else if (x.containsKey("isPlaying")) t.playing = bool(x.get("isPlaying"));
                else if (x.containsKey("playstate")) t.playing = bool(x.get("playstate"));
                t.durationMs = num(x, "duration", "length", "total_time", "DURATION");
                t.positionMs = num(x, "position", "playbackPosition", "current_time", "POSITION");
                if (t.durationMs > 0 && t.durationMs < 36000) t.durationMs *= 1000; // venía en segundos
                if (t.positionMs > 0 && t.durationMs > 0 && t.positionMs < 36000 && t.durationMs >= 36000 && t.positionMs * 1000 <= t.durationMs) t.positionMs *= 1000;
                t.source = sourceFromAction(a);
                if (t.title == null && t.artist == null && t.playing == null) return;
                emit(t);
            } catch (Throwable ignored) { }
        }
    };

    // ── pantallas TW (com.tw.bt) ──
    private long twLastPos = -1, twMovedAt;
    private boolean twPlaying;

    /** El aviso de com.tw.bt no dice si suena: si el tiempo avanza, suena; si deja de avanzar 3 s, está en pausa. */
    private final Runnable twPause = new Runnable() { public void run() {
        if (!twPlaying || android.os.SystemClock.elapsedRealtime() - twMovedAt < 2900) return;
        twPlaying = false;
        Track t = new Track();
        t.origin = "bt";
        t.source = "Bluetooth";
        t.title = btTitle;
        t.artist = btArtist;
        t.playing = false;
        if (t.title != null || t.artist != null) emit(t);
    }};

    private boolean handleTw(Bundle x) {
        Track t = new Track();
        t.origin = "bt";
        t.source = "Bluetooth";
        t.title = str(x, "musicTitle");
        t.artist = str(x, "musicArtist");
        long pos = num(x, "musicProgress"), dur = num(x, "musicDuration");
        boolean secs = dur > 0 && dur < 36000;            // en ms; si viniera en segundos
        if (dur > 0) t.durationMs = secs ? dur * 1000 : dur;
        if (pos >= 0) t.positionMs = secs ? pos * 1000 : pos;
        Tw.noteReceived(t.title, t.artist, t.positionMs, t.durationMs);
        boolean newSong = t.title != null && !t.title.equals(btTitle);
        if (t.title != null) btTitle = t.title;
        if (t.artist != null) btArtist = t.artist;
        if (pos >= 0) {
            if (twLastPos >= 0 && pos != twLastPos && !newSong) {
                twPlaying = true;
                twMovedAt = android.os.SystemClock.elapsedRealtime();
                t.playing = true;
                ui.removeCallbacks(twPause);
                ui.postDelayed(twPause, 3000);
            } else if (twPlaying) t.playing = true;
            twLastPos = pos;
        }
        if (t.title == null && t.artist == null) {
            // el celular se desconectó (com.tw.bt borra la canción): se deja de mostrar
            if (btTitle == null && btArtist == null) return true;
            btTitle = null; btArtist = null; twPlaying = false; twLastPos = -1;
            t.clear = true;
            t.playing = false;
        }
        emit(t);
        return true;
    }

    /** Avisos propios de la pantalla (Bluetooth Autochips y widget multimedia Clinkway). */
    private boolean handleVendor(String a, Bundle x) {
        if (Tw.SEND_ID3.equals(a)) return handleTw(x);
        if (Mtc.REPORT.equals(a) && x != null && x.containsKey("connect_state")) {
            handleMtc(Mtc.intOf(x.get("connect_state")), Mtc.intOf(x.get("connect_avstate")), null);
            return true;
        }
        if (Tw.BT_CONNECTED.equals(a)) {
            ui.postDelayed(new Runnable() { public void run() { Tw.ask(ctx); } }, 1500);
            return true;
        }
        if (AVRCP_MEDIA.equals(a)) {
            Track t = new Track();
            t.origin = "bt";
            t.source = "Bluetooth";
            t.title = str(x, AVRCP + "extra.MEDIA_TITLE");
            t.artist = str(x, AVRCP + "extra.MEDIA_ARTIST");
            if (t.title != null) btTitle = t.title;
            if (t.artist != null) btArtist = t.artist;
            t.album = str(x, AVRCP + "extra.MEIDA_ALBUM", AVRCP + "extra.MEDIA_ALBUM");
            emit(t);
            return true;
        }
        if (AVRCP_PLAYBACK.equals(a)) {
            Track t = new Track();
            t.origin = "bt";
            t.source = "Bluetooth";
            t.title = btTitle;   // el aviso de tiempo no trae título: se usa el último conocido
            t.artist = btArtist;
            long len = num(x, AVRCP + "extra.MEDIA_LENGTH");
            long pos = num(x, AVRCP + "extra.MEDIA_POSITION");
            if (len > 0) t.durationMs = len;
            if (pos >= 0) t.positionMs = pos;
            Object st = x.get(AVRCP + "extra.PLAYBACK_STATUS");
            if (st instanceof Number) t.playing = ((Number) st).intValue() == 1;
            emit(t);
            return true;
        }
        if (CLW_INFO.equals(a) || CLW_STATE.equals(a) || CLW_TIME.equals(a) || CLW_IMAGE.equals(a)) {
            Track t = new Track();
            int type = x.containsKey("Media_Type") ? x.getInt("Media_Type", -1) : -1;
            t.source = type == 3 ? "Bluetooth" : "Equipo";
            t.origin = type == 3 ? "bt" : "unit";
            if (CLW_INFO.equals(a)) {
                t.title = str(x, "Media_Title");
                t.artist = str(x, "Media_Artist");
                t.album = str(x, "Media_Album");
                if (type == 3) { if (t.title != null) btTitle = t.title; if (t.artist != null) btArtist = t.artist; }
            } else if (CLW_STATE.equals(a)) {
                Object st = x.get("Play_State");
                if (st != null) t.playing = bool(st);
            } else if (CLW_TIME.equals(a)) {
                long cur = num(x, "Media_Current_Time");
                long tot = num(x, "Media_Total_Time");
                if (tot > 0) t.durationMs = tot;
                if (cur >= 0) t.positionMs = cur;
            } else {
                Object img = x.get("Media_Image");
                if (img == null) img = x.get("artwork");
                if (img instanceof Bitmap) { t.art = (Bitmap) img; t.artSet = true; }
                else if (img instanceof String) {
                    try { t.art = android.graphics.BitmapFactory.decodeFile((String) img); t.artSet = t.art != null; } catch (Throwable ignored) { }
                } else if (img instanceof byte[]) {
                    byte[] b = (byte[]) img;
                    try { t.art = android.graphics.BitmapFactory.decodeByteArray(b, 0, b.length); t.artSet = t.art != null; } catch (Throwable ignored) { }
                }
                if (!t.artSet) return true;
            }
            emit(t);
            return true;
        }
        return false;
    }

    // ── Bluetooth del sistema (AVRCP de Android 5+): para el diagnóstico ──
    static String avrcpLast = "ninguno";
    static long avrcpAt;
    static int avrcpCount;

    /** Aviso TRACK_EVENT del Bluetooth del sistema: canción (MediaMetadata) y/o estado (PlaybackState). */
    private boolean handleAvrcp(Bundle x) {
        Track t = new Track();
        t.origin = "bt";
        t.source = "Bluetooth";
        int got = AvrcpMeta.fill(x, t);
        if (got == 0) return false;
        if ((got & AvrcpMeta.META) != 0) {
            btTitle = t.title;
            btArtist = t.artist;
        } else {
            t.title = btTitle;   // el aviso de estado no trae la canción: se usa la última conocida
            t.artist = btArtist;
        }
        avrcpCount++;
        avrcpAt = android.os.SystemClock.elapsedRealtime();
        avrcpLast = "«" + btTitle + "» — " + btArtist
                + (t.playing == null ? "" : t.playing ? " · sonando" : " · en pausa")
                + (t.positionMs >= 0 ? " · " + (t.positionMs / 1000) + " s" : "");
        if (t.title == null && t.artist == null && t.playing == null) return true;
        emit(t);
        return true;
    }

    private String sourceFromAction(String a) {
        String l = a.toLowerCase();
        if (l.contains("bluetooth") || l.contains(".bt") || l.contains("avrcp") || l.contains("a2dp")) return "Bluetooth";
        if (l.contains("spotify")) return "Spotify";
        if (l.contains("playerpro")) return "PlayerPro";
        if (l.contains("maxmpz")) return "Poweramp";
        if (l.contains("deezer")) return "Deezer";
        if (l.contains("vlc")) return "VLC";
        if (l.contains("com.android.music")) return "Música";
        String s = a.substring(0, a.lastIndexOf('.'));
        String[] p = s.split("\\.");
        String n = p.length > 1 ? p[1] : p[0];
        return n.substring(0, 1).toUpperCase() + n.substring(1);
    }

    private static String str(Bundle x, String... keys) {
        for (String k : keys) {
            Object o = x.get(k);
            if (o instanceof String && ((String) o).trim().length() > 0
                    && !"Not Provided".equalsIgnoreCase(((String) o).trim()) && !"unknown".equalsIgnoreCase(((String) o).trim())) return ((String) o).trim();
        }
        return null;
    }

    private static long num(Bundle x, String... keys) {
        for (String k : keys) {
            Object o = x.get(k);
            if (o instanceof Number) return ((Number) o).longValue();
            if (o instanceof String) try { return Long.parseLong(((String) o).trim()); } catch (Exception ignored) { }
        }
        return -1;
    }

    private static Boolean bool(Object o) {
        if (o instanceof Boolean) return (Boolean) o;
        if (o instanceof Number) { int v = ((Number) o).intValue(); return v == 1 || v == 3; }
        if (o instanceof String) return "true".equalsIgnoreCase((String) o) || "1".equals(o) || "playing".equalsIgnoreCase((String) o);
        return null;
    }

    private void emit(final Track t) {
        ui.post(new Runnable() { public void run() { listener.onTrack(t); } });
    }

    // ── pantalla de control remoto del sistema ──
    private void registerDisplay() {
        if (android.os.Build.VERSION.SDK_INT < 14 || android.os.Build.VERSION.SDK_INT > 18) return;
        try {
            Class<?> rcd = Class.forName("android.media.IRemoteControlDisplay");
            display = Class.forName("com.stradaos.launcher.RcDisplay").getConstructor(RcCallback.class).newInstance(new Display());
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            try {
                AudioManager.class.getMethod("registerRemoteControlDisplay", rcd).invoke(am, display);
            } catch (NoSuchMethodException e) {
                AudioManager.class.getMethod("registerRemoteControlDisplay", rcd, int.class, int.class)
                    .invoke(am, display, 300, 300);
            }
            try { // pedir carátula (Android 4.0–4.2)
                AudioManager.class.getMethod("remoteControlDisplayUsesBitmapSize", rcd, int.class, int.class)
                    .invoke(am, display, 300, 300);
            } catch (Throwable ignored) { }
        } catch (Throwable e) {
            display = null;
        }
    }

    private void unregisterDisplay() {
        if (display == null) return;
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            AudioManager.class.getMethod("unregisterRemoteControlDisplay", Class.forName("android.media.IRemoteControlDisplay")).invoke(am, display);
        } catch (Throwable ignored) { }
        display = null;
    }

    private String sourceFrom(PendingIntent pi) {
        try {
            String pkg = pi.getTargetPackage();
            android.content.pm.PackageManager pm = ctx.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Throwable e) {
            return null;
        }
    }

    private Track fromMeta(Bundle m) {
        Track t = new Track();
        t.origin = "rcc";
        t.source = lastSource;
        if (m != null) {
            t.title = m.getString("7");                       // TITLE
            t.artist = m.getString("2");                      // ARTIST
            if (t.artist == null) t.artist = m.getString("13"); // ALBUMARTIST
            t.album = m.getString("1");                       // ALBUM
            try { long d = m.getLong("9", -1); if (d > 0) t.durationMs = d; } catch (Throwable ignored) { }
        }
        return t;
    }

    private class Display implements RcCallback {
        public void clientId(PendingIntent pi, boolean clearing) {
            try {
                if (clearing) {
                    lastSource = null;
                    lastMeta = null;
                    Track t = new Track();
                    t.origin = "rcc";
                    t.clear = true;
                    t.artSet = true;
                    emit(t);
                } else if (pi != null) {
                    lastSource = sourceFrom(pi);
                }
            } catch (Throwable ignored) { }
        }
        public void playbackState(int state, long pos) {
            try {
                Track tr = fromMeta(lastMeta);
                tr.playing = state == 3 || state == 4 || state == 5 || state == 8;
                if (pos >= 0) tr.positionMs = pos;
                emit(tr);
            } catch (Throwable ignored) { }
        }
        public void metadata(Bundle m) {
            try { lastMeta = m; emit(fromMeta(m)); } catch (Throwable ignored) { }
        }
        public void artwork(Bitmap b) {
            try {
                Track t = fromMeta(lastMeta);
                t.art = b == null ? null : b.copy(Bitmap.Config.ARGB_8888, false);
                t.artSet = true;
                emit(t);
            } catch (Throwable ignored) { }
        }
        public void allMetadata(Bundle m, Bitmap b) {
            try {
                lastMeta = m;
                Track t = fromMeta(m);
                t.art = b == null ? null : b.copy(Bitmap.Config.ARGB_8888, false);
                t.artSet = true;
                emit(t);
            } catch (Throwable ignored) { }
        }
    }
}
