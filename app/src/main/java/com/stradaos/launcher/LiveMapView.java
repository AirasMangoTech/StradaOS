package com.stradaos.launcher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.LruCache;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

import java.io.File;
import java.io.FileOutputStream;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;

/**
 * Mapa en vivo: teselas de OpenStreetMap centradas en tu posición GPS (en modo oscuro se oscurecen).
 * Guarda las teselas en el equipo para verlas sin internet por donde ya pasaste, y si hay un mapa sin conexión
 * (archivo .map, ver OfflineMap) lo dibuja desde el archivo.
 *
 * Movimiento: el GPS da una posición por segundo; entre una y otra la posición y el rumbo se interpolan y el mapa
 * se redibuja a ~30 cuadros por segundo, para que la flecha avance suave y no a saltos.
 *
 * Dos modos (2.35): «Seguir» (centrado en el carro, como siempre) y «Explorar» (se entra tocando el mapa: se arrastra
 * con el dedo, se acerca o aleja con dos dedos, doble toque o los botones + y −, del zoom 4 —todo el país— al máximo de
 * la fuente). En «Explorar» el norte queda arriba; el botón de centrar vuelve a «Seguir», y con el carro andando vuelve
 * solo tras {@link #RETURN_MS} sin tocarlo.
 */
public class LiveMapView extends View {
    // proveedores en orden: si uno falla en esta pantalla (TLS antiguo, bloqueo), se prueba el siguiente
    // {z} {x} {y}. CARTO ya exige clave (devolvía "API KEY REQUIRED"), así que se usan fuentes sin clave.
    static final String ESRI = "https://server.arcgisonline.com/ArcGIS/rest/services/Canvas/";
    // Las fuentes por http redirigen a https (HTTP 301), y los CDN grandes (Esri, OSM) exigen cifrados
    // que Android 4.x no tiene. Los servidores comunitarios (Alemania, Francia, OpenTopoMap) suelen
    // aceptar cifrados más antiguos. El usuario también puede poner su propia fuente.
    static final String[] URLS = {
        "",                                                          // 0: fuente personalizada (ajustes)
        "https://tile.openstreetmap.de/{z}/{x}/{y}.png",
        "https://a.tile.openstreetmap.fr/osmfr/{z}/{x}/{y}.png",
        "https://tile-a.openstreetmap.fr/hot/{z}/{x}/{y}.png",
        "https://a.tile.opentopomap.org/{z}/{x}/{y}.png",
        ESRI + "World_Dark_Gray_Base/MapServer/tile/{z}/{y}/{x}",
        "https://tile.openstreetmap.org/{z}/{x}/{y}.png",
    };
    static final String[] LABELS = {null, null, null, null, null, ESRI + "World_Dark_Gray_Reference/MapServer/tile/{z}/{y}/{x}", null};
    static final boolean[] DARKEN = {true, true, true, true, true, false, true};
    static final String[] NAMES = {"Personalizada", "OSM Alemania", "OSM Francia", "OSM Humanitario", "OpenTopoMap", "Esri gris oscuro", "OpenStreetMap"};
    static final int[] MAXZ = {18, 18, 18, 18, 17, 16, 18};
    static final String[] ERR = new String[7];
    static int rounds;      // vueltas completas sin éxito
    static int provider = 1;             // índice del que funciona
    static String lastError = "—";
    static int okCount;

    // capas de una tesela: 0 mapa, 1 nombres (Esri), 2 mapa sin conexión (archivo), 3 tráfico en vivo
    private static final int L_BASE = 0, L_LABELS = 1, L_FILE = 2, L_TRAFFIC = 3;
    private static final int FRAME_MS = 33;   // ~30 cuadros por segundo mientras se mueve
    private static final long TRAFFIC_TTL_MS = 240000L; // refresco cada 4 minutos
    static volatile int trafficGen;
    public static void clearTrafficCache() { trafficGen++; mem.evictAll(); }

    // ── mapa sin conexión (archivo .map), compartido entre vistas ──
    static OfflineMap fileMap;
    static String fileErr;
    // 2.49 (#126): al encender el carro, la memoria o la USB del .map a veces todavía no está lista y abrirlo falla; antes
    // no se volvía a intentar hasta entrar a Ajustes → Mapa. Ahora se reintenta solo (3 s, 6 s, 10 s… hasta ~5 min) y
    // las vistas del mapa se redibujan al lograrlo.
    private static int fileTries;
    private static long fileRetryAt;
    static String fileRetryInfo = "";
    private static final Handler FILE_UI = new Handler(Looper.getMainLooper());
    private static final java.util.ArrayList<java.lang.ref.WeakReference<LiveMapView>> VIEWS = new java.util.ArrayList<java.lang.ref.WeakReference<LiveMapView>>();

    private static void fileRetry(final Context c) {
        if (fileTries >= 30) return;
        long wait = fileTries < 3 ? 3000 : fileTries < 6 ? 6000 : 10000;
        fileTries++;
        fileRetryAt = android.os.SystemClock.uptimeMillis() + wait;
        final Context app = c.getApplicationContext();
        FILE_UI.removeCallbacksAndMessages(null);
        FILE_UI.postDelayed(new Runnable() { public void run() {
            if (fileMap != null || app.getSharedPreferences("launcher", 0).getString("map_file", "").length() == 0) return;
            loadFile(app);
            if (fileMap != null) {
                fileRetryInfo = "abierto en el intento " + (fileTries + 1);
                android.util.Log.i("StradaMapa", "mapa sin conexión abierto en el intento " + (fileTries + 1));
                redrawAll();
            }
        }}, wait);
    }

    /** Redibuja todas las vistas del mapa (el .map se abrió o cambió). */
    static void redrawAll() {
        synchronized (VIEWS) {
            for (int i = VIEWS.size() - 1; i >= 0; i--) {
                LiveMapView v = VIEWS.get(i).get();
                if (v == null) VIEWS.remove(i); else { v.netCheckAt = 0; v.invalidate(); }
            }
        }
    }

    /** Abre (o cierra) el mapa sin conexión según el ajuste «map_file». */
    static void loadFile(Context c) {
        if (Canal.PLAY) Store.init(c);
        String p = c.getSharedPreferences("launcher", 0).getString("map_file", "");
        if (p.length() == 0) {
            if (fileMap != null) { fileMap.close(); mem.evictAll(); labelMem.evictAll(); }
            fileMap = null; fileErr = null; fileTries = 0;
            return;
        }
        if (fileMap != null && fileMap.id.equals(p)) return;
        if (fileMap != null) {
            fileMap.close();
            fileMap = null;
            mem.evictAll();   // otro archivo: lo ya dibujado no sirve
            labelMem.evictAll();
        }
        // 2.53: mientras el archivo no abre (se borró, sin permiso, la USB aún no está) no se toca lo que se ve. Antes cada
        // reintento de fileRetry vaciaba la memoria y el mapa de internet se apagaba y volvía a entrar: cada 10 s durante unos
        // 5 minutos (S23 Ultra de Andrés, 16 dic.)
        try {
            OfflineMap m = Canal.PLAY && Store.isContent(p) ? OfflineMap.open(android.net.Uri.parse(p)) : OfflineMap.open(new File(p));
            dropFileTiles();
            fileMap = m;
            fileErr = null;
        } catch (Throwable e) {
            fileErr = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            fileRetry(c);
        }
    }

    /** Quita de la memoria solo lo dibujado desde un archivo .map; las teselas de internet siguen sirviendo. */
    private static void dropFileTiles() {
        for (Long k : mem.snapshot().keySet()) if (((int) (k >>> 61) & 3) == L_FILE) mem.remove(k);
        labelMem.evictAll();
    }

    // ── «Explorar» (2.35) ──
    /** Avisa al entrar o salir de «Explorar» (Carbono esconde el reproductor y el clima flotantes). */
    interface Listener { void onExplore(boolean on); }
    /** La velocidad de ahora en km/h (GPS o escáner); NaN si no se sabe. La pone Main. */
    interface Speed { float kmh(); }
    static Speed speedSrc;
    static final int MINZ = 4;
    /** Con el carro andando, vuelve a «Seguir» tras este tiempo sin tocar el mapa (decisión de Andrés: 10 a 15 s). */
    static final long RETURN_MS = 12000;
    Listener exploreListener;
    private boolean exploring, ownButtons, dragExplores = true;
    /** Centro explorado en coordenadas del mundo (0 a 1 en x y en y, Mercator). */
    private double eX, eY;
    private int savedZoom;
    private boolean savedUserZoom;
    private long lastTouch;
    /** Pellizco en curso: escala sobre el zoom entero (entre 0,5 y 2) alrededor del punto entre los dedos. */
    private float pinch = 1f, pinchX, pinchY;
    // Giro con dos dedos: el rumbo que queda arriba (grados, 0 = norte). Sigue al rehacer el mapa (estático) y al volver a
    // seguir al carro con «Norte arriba»; con «Según tu dirección», siguiendo manda el rumbo del carro. El botón de centrar
    // lo devuelve al norte, y cerca del norte (±10°) se endereza solo al soltar.
    static float userRot;
    private boolean twisting;
    private float twistA0, twistRot0;
    private float ctlTop, ctlBottom, navTopY = -1, navReserve;
    /** Lado del botón redondo del navegador: 1 derecha, -1 izquierda, 0 no hay. */
    private int navSide;
    private int pressedBtn = -1;
    private final RectF[] btn = {new RectF(), new RectF(), new RectF()};   // +, −, centrar
    private final Paint btnBg = new Paint(Paint.ANTI_ALIAS_FLAG), btnFg = new Paint(Paint.ANTI_ALIAS_FLAG);
    private GestureDetector gd;
    private ScaleGestureDetector sgd;

    private final float s;
    private final float radius;
    private final int fileTile;                 // tamaño en px de las teselas dibujadas desde el archivo
    private final File dir;
    private final Handler ui = new Handler(Looper.getMainLooper());
    // compartida entre vistas: al reconstruir el inicio (cambiar un ajuste) no se vuelve a dibujar todo
    // 2.43: ~20 MB como siempre; si la app tiene mucha memoria (pantallas densas, donde cada tesela del archivo pesa
    // hasta 4 veces más), hasta 40 MB: la vista inclinada muestra más teselas a la vez
    static final LruCache<Long, Bitmap> mem = new LruCache<Long, Bitmap>(memBytes()) {
        @Override protected int sizeOf(Long k, Bitmap b) { return b.getRowBytes() * b.getHeight(); }
        @Override protected void entryRemoved(boolean evicted, Long k, Bitmap old, Bitmap now) {
            if (evicted && now == null) synchronized (dropped) { if (dropped.size() > 600) dropped.clear(); dropped.put(k, SystemClock.uptimeMillis()); }
        }
    };
    /** 2.53: teselas que salieron de la memoria y se volvieron a pedir antes de 15 s: si crece, la memoria no alcanza para lo que se ve. */
    private static final HashMap<Long, Long> dropped = new HashMap<Long, Long>();
    static int thrash;
    private static void back(long k) {
        synchronized (dropped) {
            Long at = dropped.remove(k);
            if (at != null && SystemClock.uptimeMillis() - at < 15000) thrash++;
        }
    }
    private static int memBytes() {
        long max = Runtime.getRuntime().maxMemory();
        // 2.53: con Cristal el mapa llena la pantalla: hasta 64 teselas a la vez, y 850 KB cada una las del archivo en un
        // celular denso. Desde Android 8 las imágenes no gastan la memoria de Java, así que se puede guardar más
        if (android.os.Build.VERSION.SDK_INT >= 26 && max >= 190L * 1024 * 1024) return (max >= 250L * 1024 * 1024 ? 96 : 64) * 1024 * 1024;
        return (int) Math.max(20L * 1024 * 1024, Math.min(40L * 1024 * 1024, max / 8));
    }
    /**
     * 2.53 (Cristal): el mapa llena la pantalla y, con las teselas aún sin guardar, aparecían de golpe una por una (y detrás del
     * vidrio se veía como un parpadeo). Con soft, cada una entra en SOFT_MS encima de lo que ya se veía.
     */
    boolean soft;
    private static final int SOFT_MS = 260;
    private final HashMap<Long, Long> born = new HashMap<Long, Long>();

    private void arrived(long k) {
        if (!soft) return;
        if (born.size() > 400) born.clear();
        born.put(k, SystemClock.uptimeMillis());
    }

    /** Cuánto se ve ya la tesela recién llegada (0 a 1). */
    private float shown(long k, long now) {
        if (!soft || born.isEmpty()) return 1f;
        Long at = born.get(k);
        if (at == null) return 1f;
        float f = (now - at) / (float) SOFT_MS;
        if (f >= 1f) { born.remove(k); return 1f; }
        return Math.max(0f, f);
    }

    private final HashSet<Long> pending = new HashSet<Long>();
    private final HashSet<Long> failed = new HashSet<Long>();
    private final LinkedList<Long> queue = new LinkedList<Long>();
    private int workers;

    // posición: destino (última lectura del GPS) y la que se está mostrando, que avanza hacia él
    private double tLat = Double.NaN, tLon = Double.NaN;
    private float tBr = Float.NaN;
    private double aLat, aLon, dLat = Double.NaN, dLon = Double.NaN;
    private float aBr, dBr = Float.NaN;
    private long aStart, aDur = 1, lastFixAt;
    private int zoom = 16;
    private int netErrors;

    // Zoom suave (en «Seguir»): «zoom» es el nivel al que se va; zv es el que se ve, que llega a él en ZOOM_MS (antes
    // saltaba de golpe, p. ej. al pasar de 70 km/h). Mientras cambia, se agrandan o achican las teselas que ya se estaban
    // viendo y se piden las del nivel nuevo; lo que falte se cubre con lo que haya en memoria de otro nivel (drawFallback).
    // En «Explorar» el zoom cambia como hasta ahora (zv = zoom): el pellizco y el doble toque llevan su propia escala.
    private static final int ZOOM_MS = 800;
    private float zv = 16, zFrom = 16;
    private long zStart;
    // Al terminar, las teselas que se veían se desvanecen encima de las nuevas en FADE_MS, para que los nombres no
    // cambien de tamaño de golpe. Solo con el mapa opaco: con las teselas translúcidas (Aurora, Cobalto, Faro), dos
    // capas juntas se verían más oscuras un momento.
    private static final int FADE_MS = 250;
    private int lastLv = -1, fadeLv = -1;
    private long fadeAt;
    private float lastKmh = Float.NaN;   // última velocidad (para volver al zoom según la velocidad)

    private final Paint tile = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint grid = new Paint();
    private final Paint arrow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint halo = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corner = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint routeOut = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint routeIn = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint routeBack = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint destPin = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path corners = new Path();
    // Tema Aurora (2.24): el fondo de la pantalla detrás del mapa. Con él se tapan las esquinas (en vez del color
    // liso, que en Aurora se veía como puntas) y las teselas se dibujan un poco transparentes encima. Barato: es un
    // rectángulo con un BitmapShader del fondo ya pintado; no hay capas por software ni clipPath.
    private Bitmap backdrop;
    private View backHolder;
    private final Paint back = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final android.graphics.Matrix backM = new android.graphics.Matrix();
    private final int[] locA = new int[2], locB = new int[2];

    // Tema Faro (2.25): el mapa en el tono del tema. Mismas teselas que Cobalto, con menos color (gris azulado en
    // oscuro, suave en claro). Es un filtro de color al dibujar (la GPU lo hace gratis); el tráfico conserva sus colores.
    private final Paint tileTone = new Paint(Paint.FILTER_BITMAP_FLAG);
    private boolean toned;
    void setTone(android.graphics.ColorFilter f) {
        toned = f != null;
        tileTone.setColorFilter(f);
        invalidate();
    }

    // Tema Faro (2.25): dónde va la atribución de OSM (px; alineada a la izquierda), si no se navega.
    private float attrX = -1, attrY = -1;
    private boolean attrCenter;
    void setAttribution(float x, float y) { attrX = x; attrY = y; attrCenter = false; attrMaxW = 0; invalidate(); }
    /** Sport Cockpit: la atribución centrada en x (dentro del círculo o de la píldora). */
    void setAttributionCentered(float x, float y) { setAttributionCentered(x, y, 0); }
    /** Igual, pero sin pasar de maxW px: se achica o va en dos líneas (el círculo de Sport Cockpit, con el mapa sin conexión). */
    void setAttributionCentered(float x, float y, float maxW) { setAttributionCentered(x, y, maxW, false); }
    /**
     * 2.50 r3: arriba del círculo de Cabina (top). Abajo del círculo no dejaba sitio para el carro «Abajo» y la píldora
     * del nombre. Arriba, si va en dos líneas, la corta («mapsforge») va primero, donde el círculo es más angosto.
     */
    void setAttributionCentered(float x, float y, float maxW, boolean top) { attrX = x; attrY = y; attrCenter = true; attrMaxW = maxW; attrTopFirst = top; invalidate(); }
    private float attrMaxW;
    private boolean attrTopFirst;

    // Sport Cockpit (2.40): el mapa llena la píldora, pero en «Cabina» solo se ve por un hueco redondo. El carro se
    // centra en ese hueco (focus, en px); el hueco crece hasta la píldora y el centro lo sigue cuadro a cuadro.
    private boolean focusOn;
    private float fL, fT, fR, fB;
    void setHoleFocus(float l, float t, float r, float b) {
        focusOn = true; fL = l; fT = t; fR = r; fB = b;
        invalidate();
    }
    void clearHoleFocus() { if (focusOn) { focusOn = false; invalidate(); } }

    // 2.50 r3 (Andrés, Picanto): en la vista Mapa de Sport Cockpit la pestaña de la hora y el clima tapa el centro de
    // abajo del mapa; la píldora del nombre quedaba detrás de ella. Main dice dónde está (px) y el carro sube lo justo.
    private final RectF bottomBlock = new RectF();
    void setBottomBlock(float l, float t, float r, float b) {
        if (bottomBlock.left == l && bottomBlock.top == t && bottomBlock.right == r && bottomBlock.bottom == b) return;
        bottomBlock.set(l, t, r, b);
        invalidate();
    }
    void clearBottomBlock() { if (!bottomBlock.isEmpty()) { bottomBlock.setEmpty(); invalidate(); } }

    // 2.50 r3: botones y tarjetas que flotan encima del mapa (los temas gratis y Aurora/Cobalto/Mirage): los globitos de
    // las calles que cruzan no se ponen encima. Se miden en cada cuadro (el botón del navegador baja con el panel plegado).
    private View[] floating = new View[0];
    private android.view.ViewGroup floatGroup;   // Faro, Carbono, Cards y Cockpit: una capa del tamaño del mapa; cuentan sus hijos
    private final int[] locF = new int[2];
    void setFloating(View... vs) { floating = vs != null ? vs : new View[0]; }
    void setFloatingGroup(android.view.ViewGroup g) { floatGroup = g; }

    private void addFloating(java.util.ArrayList<RectF> into) {
        android.view.ViewGroup g = floatGroup;
        if (floating.length == 0 && g == null) return;
        getLocationInWindow(locA);
        for (View v : floating) addFloatingView(v, into);
        if (g != null && g.getVisibility() == View.VISIBLE && g.getAlpha() >= 0.05f)
            for (int i = 0; i < g.getChildCount(); i++) addFloatingView(g.getChildAt(i), into);
    }

    private void addFloatingView(View v, java.util.ArrayList<RectF> into) {
        if (v == null || v.getVisibility() != View.VISIBLE || v.getAlpha() < 0.05f || v.getWidth() <= 0) return;
        v.getLocationInWindow(locF);
        float x = locF[0] - locA[0], y = locF[1] - locA[1];
        into.add(new RectF(x - 4 * s, y - 4 * s, x + v.getWidth() + 4 * s, y + v.getHeight() + 4 * s));
    }

    /** Cuánto se mete hacia adentro el borde del hueco (círculo o píldora de Sport Cockpit) a la altura y; 0 sin hueco. */
    private float holeInset(float y) {
        if (!focusOn) return 0;
        float rad = Math.min(fR - fL, fB - fT) / 2f;
        float dy = y < fT + rad ? fT + rad - y : y > fB - rad ? y - (fB - rad) : 0;
        if (dy <= 0) return 0;
        if (dy >= rad) return rad;
        return rad - (float) Math.sqrt(rad * rad - dy * dy);
    }

    /** ¿El rectángulo se ve entero dentro del hueco? (sin hueco, siempre) */
    private boolean inHole(RectF r) {
        if (!focusOn) return true;
        float tol = 2 * s;
        if (r.top < fT - tol || r.bottom > fB + tol) return false;
        float in = Math.max(holeInset(r.top), holeInset(r.bottom)) - tol;
        return r.left >= fL + in && r.right <= fR - in;
    }

    // Tema Cobalto: el mapa se difumina hacia un borde (1 = derecha, 2 = abajo) hasta quedar en el fondo.
    private int fadeEdge;
    private float fadeLen;

    void setFade(int edge, float len) {
        fadeEdge = edge;
        fadeLen = len;
        invalidate();
    }

    /** Franjas del fondo con opacidad creciente (sin capas ni ComposeShader: barato también en Android 4.1). */
    private void drawFade(Canvas c, float w, float h) {
        if (fadeEdge == 0 || fadeLen <= 0) return;
        int n = 32;
        float len = Math.min(fadeLen, fadeEdge == 1 ? w : h), step = len / n, e0 = (fadeEdge == 1 ? w : h) - len;
        for (int i = 0; i < n; i++) {
            float t = (i + 1f) / n;
            back.setAlpha(Math.round(255 * t * t * (3 - 2 * t)));   // curva suave
            // bordes en píxeles enteros y sin pisarse: si se pisan quedan rayitas más oscuras
            float a0 = Math.round(e0 + i * step), a1 = i == n - 1 ? (fadeEdge == 1 ? w : h) : Math.round(e0 + (i + 1) * step);
            if (fadeEdge == 1) c.drawRect(a0, 0, a1, h, back);
            else c.drawRect(0, a0, w, a1, back);
        }
        back.setAlpha(255);
    }

    /** holder: la vista que tiene el fondo estirado a su tamaño. alpha: opacidad de las teselas (1 = como siempre). */
    void setBackdrop(Bitmap bmp, View holder, float alpha) {
        backdrop = bmp;
        backHolder = holder;
        if (bmp != null) back.setShader(new android.graphics.BitmapShader(bmp, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP));
        else back.setShader(null);
        tile.setAlpha(bmp != null ? Math.round(255 * Math.max(0.5f, Math.min(1f, alpha))) : 255);
        invalidate();
    }

    /** Ubica el fondo según dónde está el mapa en la ventana (también mientras se anima). */
    private boolean syncBackdrop() {
        if (backdrop == null || backHolder == null || backHolder.getWidth() <= 0) return false;
        getLocationInWindow(locA);
        backHolder.getLocationInWindow(locB);
        backM.setScale(backHolder.getWidth() / (float) backdrop.getWidth(), backHolder.getHeight() / (float) backdrop.getHeight());
        backM.postTranslate(locB[0] - locA[0], locB[1] - locA[1]);
        back.getShader().setLocalMatrix(backM);
        return true;
    }
    private final Path tri = new Path();
    private final Path routePath = new Path();
    private final Rect dst = new Rect();

    public LiveMapView(Context c, float scale, float radiusPx) {
        super(c);
        s = scale;
        ROAD_BELOW = 27 * s;
        ROAD_PH = 28 * s;
        radius = radiusPx;
        fileTile = Math.round(256 * Math.max(1f, Math.min(2f, scale)));   // nítidas también en pantallas densas
        dir = new File(c.getCacheDir(), "tiles_v3");   // v3: se guarda la tesela original; el estilo se aplica al mostrarla
        dir.mkdirs();
        deleteOld(new File(c.getCacheDir(), "tiles"));
        deleteOld(new File(c.getCacheDir(), "tiles_v2"));
        bright = c.getSharedPreferences("launcher", 0).getInt("map_bright", 1);
        // el zoom elegido a mano sobrevive a cambios de tema/ajustes (que rehacen el mapa) y al empezar una ruta
        int kz = c.getSharedPreferences("launcher", 0).getInt("map_zoom_kept", -1);
        if (kz >= 11 && kz <= 18) { zoom = kz; userZoom = true; }
        grid.setColor(MapStyle.now() == MapStyle.MIDNIGHT ? 0xFF1C1D20 : MapStyle.now() == MapStyle.CLEAN ? 0xFFE4E4E2 : Main.MAP_LIGHT ? 0xFFD5D9E0 : 0xFF22252C);
        grid.setStrokeWidth(Math.max(1, s));
        text.setColor(Main.MAP_LIGHT ? 0x99000000 : 0x99FFFFFF);
        text.setTextSize(10 * s);
        corner.setColor(Main.BG);
        routeOut.setStyle(Paint.Style.STROKE);
        routeOut.setStrokeCap(Paint.Cap.ROUND);
        routeOut.setStrokeJoin(Paint.Join.ROUND);
        routeOut.setStrokeWidth(11 * s * MapStyle.routeK());
        routeIn.setStyle(Paint.Style.STROKE);
        routeIn.setStrokeCap(Paint.Cap.ROUND);
        routeIn.setStrokeJoin(Paint.Join.ROUND);
        routeIn.setStrokeWidth(6 * s * MapStyle.routeK());
        routeBack.setStyle(Paint.Style.STROKE);
        routeBack.setStrokeCap(Paint.Cap.ROUND);
        routeBack.setStrokeWidth(3.5f * s);
        routeBack.setPathEffect(new android.graphics.DashPathEffect(new float[]{10 * s, 8 * s}, 0));
        // Sin capa por software: el mapa se dibuja con la GPU (mucho más fluido). Las esquinas redondeadas no se
        // recortan (clipPath no funciona con GPU antes de Android 4.3): se tapan con el color del fondo.
        Net.init(c);
        sp = c.getSharedPreferences("launcher", 0);
        String custom = sp.getString("map_url", "").trim();
        URLS[0] = custom;
        if (custom.length() > 0) provider = 0;
        else if (okCount == 0) {
            // empezar por la fuente que funcionó la última vez: así, sin internet, se encuentra lo que ya está en caché
            int saved = sp.getInt("map_provider", 0);
            if (saved > 0 && saved < URLS.length) provider = saved;
        }
        loadFile(c);
        tilt3d = sp.getBoolean("map_tilt", false);
        speedZoom = sp.getInt("map_speed_zoom", 0);
        roadLabel = sp.getBoolean("map_road_name", true);
        crossLabels = sp.getBoolean("map_cross_names", true);
        fileBackup = sp.getBoolean("map_file_backup", false);
        setScreenLabels(sp.getBoolean("map_upright_names", false));
        RoadName.onChange = new Runnable() { public void run() { invalidate(); } };
        CrossNames.onChange = RoadName.onChange;
        synchronized (VIEWS) { VIEWS.add(new java.lang.ref.WeakReference<LiveMapView>(this)); }
        roadBg.setStyle(Paint.Style.FILL);
        roadTxt.setTextSize(14 * s);
        roadTxt.setFakeBoldText(true);
    }

    private final android.content.SharedPreferences sp;

    // ── 2.43 (#62): vista inclinada («3D») ──
    // El plano del mapa se inclina hacia atrás alrededor del carro (perspectiva con una Matrix: la GPU la dibuja igual
    // que el giro, sin capas por software). Solo siguiendo al carro: explorando queda plano. En Sport Cockpit se
    // inclina también dentro del círculo de Cabina y de la píldora (la cámara se mide con el hueco, no con la vista). Al entrar y salir se inclina poco a poco. Con la vista inclinada el carro baja
    // un poco (se ve más camino por delante) y arriba el mapa se desvanece hacia el fondo, donde las teselas lejanas
    // se ven chicas.
    static boolean tilt3d;
    static final float TILT = 42f;
    private float tiltV;          // inclinación que se ve ahora (0..TILT)
    private long tiltAt;
    private boolean tiltMoving;
    private final android.graphics.Matrix tiltM = new android.graphics.Matrix(), tiltInv = new android.graphics.Matrix();
    private final float[] tiltVals = new float[9], tiltPts = new float[8];
    private boolean viewTilt;
    private boolean markerInMap;   // drawMarker dentro del lienzo del mapa (ya girado e inclinado)
    private final Paint horizon = new Paint();
    private int horizonColor, horizonH;

    /** Matriz de la inclinación t (grados) alrededor de (cx, cy), con la cámara a d px. */
    private void tiltMatrix(float t, float cx, float cy, float d) {
        double r = Math.toRadians(t);
        tiltVals[0] = 1; tiltVals[1] = 0; tiltVals[2] = 0;
        tiltVals[3] = 0; tiltVals[4] = (float) Math.cos(r); tiltVals[5] = 0;
        tiltVals[6] = 0; tiltVals[7] = (float) (-Math.sin(r) / d); tiltVals[8] = 1;
        tiltM.setValues(tiltVals);
        tiltM.preTranslate(-cx, -cy);
        tiltM.postTranslate(cx, cy);
    }

    /** Inclinación de este cuadro: va hacia «want» con un deslizamiento suave (tiltMoving = hace falta otro cuadro). */
    private float stepTilt(boolean want, long now) {
        float target = want ? TILT : 0;
        long dt = Math.min(50, Math.max(0, now - tiltAt));
        tiltAt = now;
        tiltV += (target - tiltV) * (1f - (float) Math.exp(-dt / 140.0));
        if (Math.abs(target - tiltV) < 0.3f) tiltV = target;
        tiltMoving = tiltV != target;
        return tiltV;
    }

    // ── 2.43 (#85): nombre de la calle debajo de la flecha ──
    static boolean roadLabel = true;
    private final Paint roadBg = new Paint(Paint.ANTI_ALIAS_FLAG), roadTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF roadR = new RectF();

    /**
     * Etiqueta con el nombre de la vía, centrada debajo del carro (x, y). Si abajo no cabe (panel de Android Auto,
     * el reproductor de Carbono, el borde del hueco de Cabina) va encima; si tampoco, no se dibuja.
     */
    /**
     * Hasta dónde puede llegar la píldora del nombre por abajo: el panel de Android Auto y CarPlay (o el reproductor de
     * Carbono) tal como está AHORA, su flechita, el difuminado de Cobalto, el hueco de Sport Cockpit, su pestaña de la
     * hora y la atribución dentro del círculo de Cabina.
     * 2.50 r3: antes contaba también ctlBottom, que es el lugar de los botones de «Explorar» y vale como si el panel de
     * Android Auto estuviera siempre abierto: con el panel plegado (la flechita «^»), en los temas gratis y en Aurora el
     * carro «Abajo» se quedaba en el centro.
     */
    private float roadBottom(float h) {
        float bottom = h - coverB - 6 * s;
        if (fadeEdge == 2 && fadeLen > 0) bottom = Math.min(bottom, h - fadeLen * 0.55f);
        if (focusOn) {
            bottom = Math.min(bottom, fB - 6 * s);
            // 2.50 r3: en el círculo de Cabina la píldora no baja hasta donde el círculo ya es más angosto que ella
            float rad = Math.min(fR - fL, fB - fT) / 2f, hw = fR - fL;
            float m = (hw - Math.min(hw * 0.7f, roadNeedW())) / 2f - 4 * s;   // cuánto puede entrar el borde a cada lado
            if (m < rad) {
                float k = rad - Math.max(0, m);
                bottom = Math.min(bottom, fB - rad + (float) Math.sqrt(Math.max(0, rad * rad - k * k)));
            }
        }
        float w = getWidth(), cx = focusOn ? (fL + fR) / 2f : midX(w);
        float mid = focusOn ? (fT + fB) / 2f : h / 2f;
        if (!bottomBlock.isEmpty() && bottomBlock.top > mid && bottomBlock.left < cx + 60 * s && bottomBlock.right > cx - 60 * s)
            bottom = Math.min(bottom, bottomBlock.top - 6 * s);
        if (focusOn && attrCenter && !attrBox.isEmpty() && attrBox.top > mid && attrBox.left < cx + 60 * s && attrBox.right > cx - 60 * s)
            bottom = Math.min(bottom, attrBox.top - 4 * s);
        return bottom;
    }

    /** La atribución centrada (Sport Cockpit) tal como se dibujó en el último cuadro (px; vacío si no hay). */
    private final RectF attrBox = new RectF();

    /** Ancho de la píldora con el nombre de la calle de ahora (px; uno corriente si todavía no hay nombre). */
    private float roadNeedW() {
        String n = RoadName.current();
        if (n == null || n.length() == 0) return 110 * s;
        roadTxt.setTextSize(14 * s);
        return roadTxt.measureText(n) + 24 * s;
    }

    private final float ROAD_BELOW, ROAD_PH;   // separación carro → píldora y alto de la píldora (px)

    private void drawRoadName(Canvas c, float x, float y, float w, float h) {
        roadR.setEmpty();
        String n = RoadName.current();
        if (n == null) return;
        float l = leftInset + padL + 8 * s, r = w - rightInset - padR - 8 * s;
        float bottom = roadBottom(h), top = 6 * s;
        if (focusOn) { l = Math.max(l, fL + 6 * s); r = Math.min(r, fR - 6 * s); top = fT + 6 * s; }
        float padX = 12 * s, ph = ROAD_PH;
        float py = y + ROAD_BELOW;
        if (py + ph > bottom + 0.5f) py = Math.min(y - 30 * s - ph, Math.max(top, bottom - ph));   // abajo no cabe: encima del carro
        // 2.49: antes, con el carro «Abajo» bajo el borde útil (panel o barra encima del mapa), tampoco cabía encima y no
        // salía; ahora encima del carro basta con que quepa arriba (el carro mismo se ve ahí)
        if (py < top) return;
        // 2.50 r3: dentro del círculo de Cabina, abajo el círculo es más angosto: la píldora no pasa de su borde
        if (focusOn) {
            float in = Math.max(holeInset(py), holeInset(py + ph));
            l = Math.max(l, fL + in + 4 * s); r = Math.min(r, fR - in - 4 * s);
        }
        float maxW = Math.min(r - l, Math.min(380 * s, (w - leftInset - rightInset - padL - padR) * 0.7f));
        if (maxW < 90 * s) return;
        roadTxt.setTextSize(14 * s);
        String t = android.text.TextUtils.ellipsize(n, new android.text.TextPaint(roadTxt), maxW - 2 * padX, android.text.TextUtils.TruncateAt.END).toString();
        if (t.length() == 0) return;
        float tw = roadTxt.measureText(t), pw = tw + 2 * padX;
        float px = Math.max(l, Math.min(r - pw, x - pw / 2f));
        roadR.set(px, py, px + pw, py + ph);
        boolean light = Main.MAP_LIGHT;
        roadBg.setColor(MapStyle.panel(light));
        c.drawRoundRect(roadR, ph / 2f, ph / 2f, roadBg);
        roadBg.setColor(MapStyle.labelEdge(light));
        roadBg.setStyle(Paint.Style.STROKE);
        roadBg.setStrokeWidth(Math.max(1, s * (MapStyle.contrast() ? 1.6f : 1f)));
        c.drawRoundRect(roadR, ph / 2f, ph / 2f, roadBg);
        roadBg.setStyle(Paint.Style.FILL);
        roadTxt.setColor(light ? 0xFF1A1D24 : 0xFFFFFFFF);
        Paint.FontMetrics fm = roadTxt.getFontMetrics();
        c.drawText(t, px + padX, py + ph / 2f - (fm.ascent + fm.descent) / 2f, roadTxt);
    }

    // ── 2.49: calles que cruzan (CrossNames), globitos como los de Google Maps ──
    static boolean crossLabels = true;
    private final Paint crossBg = new Paint(Paint.ANTI_ALIAS_FLAG), crossTxt = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF crossR = new RectF();
    private final java.util.ArrayList<RectF> crossUsed = new java.util.ArrayList<RectF>();
    private final float[] projP = new float[4];

    /** Lugar en pantalla de (lat, lon) con el giro y la inclinación de este cuadro → projP[i], projP[i+1]. */
    private void project(double lat, double lon, int i, double fx, double fy, float cx, float cy, float ts, int n, float mapBr, boolean rot, boolean tilted) {
        float x = mapX(lon, fx, cx, ts, n), y = mapY(lat, fy, cy, ts, n);
        if (rot) {
            double r = Math.toRadians(-mapBr);
            float dx = x - cx, dy = y - cy, co = (float) Math.cos(r), si = (float) Math.sin(r);
            x = cx + dx * co - dy * si; y = cy + dx * si + dy * co;
        }
        projP[i] = x; projP[i + 1] = y;
    }

    private void drawCrossNames(Canvas c, double fx, double fy, float cx, float cy, float ts, int n, float mapBr, boolean rot, boolean tilted,
                                float vL, float vT, float vR, float vB, float w, float h, long now) {
        CrossNames.Label[] ls = CrossNames.labels();
        if (ls.length == 0) return;
        float l = Math.max(vL, leftInset + padL) + 6 * s, r = Math.min(vR, w - rightInset - padR) - 6 * s;
        float top = vT + (tilted ? (vB - vT) * 0.16f : 6 * s);
        // 2.50 r3: el panel de abajo tal como está ahora (coverB); ctlBottom es el lugar de los botones de «Explorar»
        float bottom = Math.min(vB, h - coverB) - 6 * s;
        if (fadeEdge == 2 && fadeLen > 0) bottom = Math.min(bottom, h - fadeLen * 0.55f);
        bottom = Math.max(bottom, Math.min(cy + 8 * s, h - 4 * s));   // 2.49: hasta la altura del carro (antes se iban antes del cruce)
        float ph = 22 * s, padX = 8 * s, gap = 10 * s;
        crossTxt.setTextSize(12 * s);
        crossTxt.setFakeBoldText(true);
        crossUsed.clear();
        if (!roadR.isEmpty()) crossUsed.add(new RectF(roadR));
        crossUsed.add(new RectF(cx - 22 * s, cy - 26 * s, cx + 22 * s, cy + 22 * s));   // la flecha del carro
        if (!bottomBlock.isEmpty()) crossUsed.add(new RectF(bottomBlock));            // Sport Cockpit: la pestaña de la hora
        if (!attrBox.isEmpty()) crossUsed.add(new RectF(attrBox));                    // Sport Cockpit: la atribución
        addFloating(crossUsed);                                                        // botones y tarjetas encima del mapa
        boolean light = Main.MAP_LIGHT, fadingIn = false;
        for (CrossNames.Label lb : ls) {
            project(lb.la, lb.lo, 0, fx, fy, cx, cy, ts, n, mapBr, rot, tilted);
            project(lb.sla, lb.slo, 2, fx, fy, cx, cy, ts, n, mapBr, rot, tilted);
            if (tilted) tiltM.mapPoints(projP);
            float px = projP[0], py = projP[1], qx = projP[2], qy = projP[3];
            if (Float.isNaN(px) || Float.isNaN(py) || Float.isInfinite(px) || Float.isInfinite(py)) continue;
            if (py < top || py > bottom || px < l - 40 * s || px > r + 40 * s) continue;
            String t = android.text.TextUtils.ellipsize(lb.text, new android.text.TextPaint(crossTxt), 150 * s, android.text.TextUtils.TruncateAt.END).toString();
            if (t.length() == 0) continue;
            float pw = crossTxt.measureText(t) + 2 * padX;
            // del lado de la pantalla hacia donde sigue la calle; centrado en la altura del cruce
            boolean right = qx >= px;
            float x0 = right ? px + gap : px - gap - pw, y0 = py - ph / 2f;
            if (x0 < l) x0 = l; if (x0 + pw > r) x0 = r - pw;
            if (x0 < l) continue;
            float xs = right ? px - gap - pw : px + gap;   // el otro lado
            boolean otherOk = xs >= l && xs + pw <= r;
            // 2.50 r3: el globito y su texto van SIEMPRE en el mismo lugar (crossR). En la r2, al pasar al otro lado se
            // movía el recuadro pero el texto seguía donde estaba: salían globitos vacíos y nombres sueltos al lado.
            // Orden: del lado de la calle; del otro lado; y, si lo que estorba es la píldora del nombre, justo encima de ella.
            float minY = top - ph / 2f;   // como antes: basta con que el cruce (la mitad del globito) esté debajo de «top»
            boolean ok = crossFits(x0, y0, pw, ph, minY);
            if (!ok && otherOk) ok = crossFits(xs, y0, pw, ph, minY);
            if (!ok && !roadR.isEmpty()) {
                float ya = roadR.top - ph - 4 * s;
                if (RectF.intersects(roadR, new RectF(x0, y0, x0 + pw, y0 + ph))) ok = crossFits(x0, ya, pw, ph, top);
                if (!ok && otherOk && RectF.intersects(roadR, new RectF(xs, y0, xs + pw, y0 + ph))) ok = crossFits(xs, ya, pw, ph, top);
            }
            if (!ok) continue;   // crossFits dejó crossR donde va
            crossUsed.add(new RectF(crossR));
            float a = lb.since == 0 ? 1f : Math.max(0f, Math.min(1f, (android.os.SystemClock.uptimeMillis() - lb.since) / 300f));
            if (a < 1f) fadingIn = true;
            int al = Math.round(a * 255);
            crossBg.setStyle(Paint.Style.FILL);
            crossBg.setColor(MapStyle.now() == MapStyle.MIDNIGHT ? 0xFF1E1F23 : MapStyle.contrast() && !light ? 0xFF000000 : light ? 0xFFFFFFFF : 0xFF2A2D33);
            crossBg.setAlpha(Math.round(al * 0.95f));
            c.drawRoundRect(crossR, 6 * s, 6 * s, crossBg);
            crossBg.setStyle(Paint.Style.STROKE);
            crossBg.setStrokeWidth(Math.max(1, s * (MapStyle.contrast() ? 1.6f : 1f)));
            crossBg.setColor(light ? 0x33000000 : 0x40FFFFFF);
            crossBg.setAlpha(Math.round(al * (MapStyle.contrast() ? 0.6f : light ? 0.2f : 0.25f)));
            c.drawRoundRect(crossR, 6 * s, 6 * s, crossBg);
            crossTxt.setColor(MapStyle.contrast() ? (light ? 0xFF000000 : 0xFFFFFFFF) : light ? 0xFF3C4043 : 0xFFE8EAED);
            crossTxt.setAlpha(al);
            Paint.FontMetrics fm = crossTxt.getFontMetrics();
            c.drawText(t, crossR.left + padX, crossR.centerY() - (fm.ascent + fm.descent) / 2f, crossTxt);
        }
        if (fadingIn) postInvalidateDelayed(FRAME_MS);
    }

    /** Pone crossR en (x, y) y dice si ahí cabe: no más arriba de minY, sin chocar con nada y (Sport Cockpit) dentro del hueco. */
    private boolean crossFits(float x, float y, float pw, float ph, float minY) {
        crossR.set(x, y, x + pw, y + ph);
        if (y < minY || !inHole(crossR)) return false;
        for (RectF u : crossUsed) if (RectF.intersects(u, crossR)) return false;
        return true;
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        buildCorners(w, h);
    }

    private void buildCorners(float w, float h) {
        corners.reset();
        corners.setFillType(Path.FillType.EVEN_ODD);
        corners.addRect(-2, -2, w + 2, h + 2, Path.Direction.CW);
        float l = Math.min(leftInset, Math.max(0, w - 2 * radius));
        float r = Math.max(l + 2 * radius, w - Math.min(rightInset, Math.max(0, w - 2 * radius)));
        corners.addRoundRect(new RectF(l, 0, Math.min(w, r), h), radius, radius, Path.Direction.CW);
    }

    // Premium Cards (2.39): el reproductor tapa la parte izquierda del mapa. Ahí no se ve el mapa (queda el fondo del
    // tema, con su esquina redonda en el borde nuevo) y el carro se centra en lo que sí se ve. Al esconder el
    // reproductor, Main baja el valor cuadro a cuadro y el mapa «crece» hacia la izquierda sin rearmar la vista.
    private float leftInset;

    void setLeftInset(float px) {
        px = Math.max(0, px);
        if (px == leftInset) return;
        leftInset = px;
        buildCorners(getWidth(), getHeight());
        invalidate();
    }

    float leftInset() { return leftInset; }

    // 2.42 (#91): Premium Cards con el reproductor a la derecha: lo mismo, tapando la parte derecha del mapa
    private float rightInset;

    void setRightInset(float px) {
        px = Math.max(0, px);
        if (px == rightInset) return;
        rightInset = px;
        buildCorners(getWidth(), getHeight());
        invalidate();
    }

    // Cristal: el mapa llena la pantalla y el panel de vidrio flota encima. A diferencia de los de arriba, estos márgenes
    // no tapan nada: solo corren el centro del carro (y los nombres de las calles) hacia lo que queda libre.
    private float padL, padR, padB;

    void setPads(float l, float r, float b) {
        l = Math.max(0, l); r = Math.max(0, r); b = Math.max(0, b);
        if (l == padL && r == padR && b == padB) return;
        padL = l; padR = r; padB = b;
        invalidate();
    }

    /** El centro de lo que se ve, de lado a lado. */
    private float midX(float w) {
        float l = leftInset + padL, r = rightInset + padR;
        return l + (w - l - r) / 2f;
    }

    /** Cristal: cuenta los cuadros dibujados, para saber si el mapa cambió desde la última foto del vidrio. */
    int drawSeq;
    private boolean snapping;

    /** Cristal: pinta el mapa tal como está en otro lienzo (la foto chica para el vidrio), sin pedir otro cuadro. */
    void snapshot(Canvas c) {
        snapping = true;
        try { onDraw(c); } finally { snapping = false; }
    }

    private File tileFile(int pv, int layer, int z, int x, int y) {
        return new File(dir, pv + "_" + layer + "_" + z + "_" + x + "_" + y + (Main.MAP_LIGHT && pv == 5 ? "L" : "") + ".png");
    }

    /** Clave de una tesela: capa, estilo (claro/oscuro y brillo), fuente, zoom, x, y. */
    private long key(int layer, int pv, int z, int x, int y) {
        int style = (Main.MAP_LIGHT ? 4 : 0) | (bright & 3);
        // 2.50 (#100): el estilo del mapa en los bits 53-54 (el zoom usa solo 5 bits: 48-52)
        // PR #107: con los nombres al derecho, la tesela del .map va sin nombres (bit 63)
        long up = layer == L_FILE && screenLabels ? 1L << 63 : 0L;
        return up | ((long) layer << 61) | ((long) style << 58) | ((long) pv << 55) | ((long) MapStyle.now() << 53)
                | ((long) z << 48) | ((long) x << 24) | (long) y;
    }

    /** Tesela guardada de cualquier fuente (sin internet vale cualquiera). Devuelve {bitmap, fuente} o null. */
    private Object[] cachedAny(int z, int x, int y) {
        for (int q = 1; q < URLS.length; q++) {
            File g = tileFile(q, 0, z, x, y);
            if (!g.exists()) continue;
            Bitmap b = BitmapFactory.decodeFile(g.getAbsolutePath());
            if (b != null) return new Object[]{b, q};
        }
        return null;
    }

    public boolean hasFix() { return !Double.isNaN(tLat); }
    private final int bright;

    /** ¿La posición actual se dibuja desde el mapa sin conexión? */
    public boolean usingFile() {
        OfflineMap f = fileMap;
        return f != null && !netFirst() && !Double.isNaN(tLat) && f.contains(tLat, tLon);
    }

    // ── 2.49: «Usar el mapa de internet si hay conexión» (map_file_backup) ──
    // Apagado (de fábrica) = como siempre: dentro del área del .map se usa el archivo. Encendido = con internet se usa el
    // mapa de internet y el archivo solo cuando no hay conexión o las teselas de internet fallan (3 errores seguidos).
    static boolean fileBackup;
    private boolean netNow;
    long netCheckAt;

    boolean netFirst() {
        if (!fileBackup || fileMap == null) return false;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - netCheckAt > 3000) {
            netCheckAt = now;
            boolean was = netNow;
            netNow = Nav.hasNetwork(getContext());
            if (was != netNow) invalidate();
        }
        return netNow && !netOffline;
    }

    /** Mapa claro → estilo oscuro (invierte y gira el tono 180°, como el "modo noche" de muchos mapas). */
    /** Modo oscuro para mapas claros: invierte, gira el tono 180° (el agua sigue azul, los parques verdes,
     *  el texto queda blanco) y aclara según el nivel de brillo (0 bajo, 1 medio, 2 alto). */
    static Bitmap darken(Bitmap src, int level) {
        Bitmap out = Bitmap.createBitmap(src.getWidth(), src.getHeight(), Bitmap.Config.ARGB_8888);
        android.graphics.ColorMatrix m = new android.graphics.ColorMatrix(new float[]{
                -1, 0, 0, 0, 255, 0, -1, 0, 0, 255, 0, 0, -1, 0, 255, 0, 0, 0, 1, 0});
        m.postConcat(new android.graphics.ColorMatrix(new float[]{
                -0.574f, 1.43f, 0.144f, 0, 0,
                0.426f, 0.43f, 0.144f, 0, 0,
                0.426f, 1.43f, -0.856f, 0, 0,
                0, 0, 0, 1, 0}));
        float lift = level <= 0 ? 14 : level == 1 ? 40 : 64, k = level <= 0 ? 0.85f : level == 1 ? 0.80f : 0.78f;
        m.postConcat(new android.graphics.ColorMatrix(new float[]{
                k, 0, 0, 0, lift, 0, k, 0, 0, lift, 0, 0, k * 1.05f, 0, lift + 4, 0, 0, 0, 1, 0}));
        Paint pt = new Paint(Paint.FILTER_BITMAP_FLAG);
        pt.setColorFilter(new android.graphics.ColorMatrixColorFilter(m));
        new Canvas(out).drawBitmap(src, 0, 0, pt);
        src.recycle();
        return out;
    }

    private static void deleteOld(final File d) {
        if (!d.exists()) return;
        new Thread(new Runnable() { public void run() {
            File[] fs = d.listFiles();
            if (fs != null) for (File f : fs) f.delete();
            d.delete();
        }}).start();
    }

    // 2.43: fluidez medida en la pantalla (cuadros seguidos mientras el mapa se mueve), para comparar 2D y 3D
    private final long[] fpsMs = new long[2];
    private final int[] fpsN = new int[2];
    private long lastDrawAt;
    private int lastTiles;

    private String fps(int i, String name) {
        if (fpsN[i] < 30) return "";
        return "\nCuadros por segundo en movimiento (" + name + "): " + Math.round(1000.0 * fpsN[i] / Math.max(1, fpsMs[i]));
    }

    public String diag() {
        int cached = 0;
        File[] fs = dir.listFiles();
        if (fs != null) cached = fs.length;
        OfflineMap f = fileMap;
        String file = f != null
                ? f.describe() + (usingFile() ? " · en uso" : " · fuera del área del archivo")
                    + (f.rendered > 0 ? "\nTeselas dibujadas desde el archivo: " + f.rendered + " · " + (f.renderMs / f.rendered) + " ms cada una" : "")
                : fileErr != null ? "error: " + fileErr + (fileTries > 0 && fileTries < 30 ? " · reintentando (" + fileTries + ")" : "") : "ninguno";
        if (f != null && fileRetryInfo.length() > 0) file += " · " + fileRetryInfo;
        if (f != null && fileBackup) file += "\nUsar el mapa de internet si hay conexión: sí" + (netFirst() ? " (ahora internet)" : " (ahora el archivo)");
        return "Posición: " + (Double.isNaN(tLat) ? "sin GPS" : String.format(java.util.Locale.US, "%.5f, %.5f", tLat, tLon))
                + "\nZoom: " + zoom + "\nMapa sin conexión: " + file
                + "\nProveedor: " + NAMES[provider]
                + (okCount == 0 && rounds > 0 ? " · ninguna fuente respondió (" + rounds + " vueltas)" : "")
                + "\nTráfico en vivo: " + (trafficTpl() != null ? "activo" : "inactivo")
                + "\nNombre de la calle: " + (roadLabel ? RoadName.info() : "apagado")
                + "\nCalles que cruzan: " + (crossLabels ? CrossNames.lastInfo : "apagado")
                + "\nVista: " + (tilt3d ? "3D" : "2D") + " · teselas en el último cuadro: " + lastTiles
                + "\nMemoria del mapa: " + (mem.size() >> 20) + " de " + (mem.maxSize() >> 20) + " MB · repetidas: " + thrash
                + fps(0, "2D") + fps(1, "3D")
                + (screenLabels && lblFrames > 0 ? "\nNombres al derecho: " + (Math.round(10.0 * lblMs / lblFrames) / 10.0) + " ms por cuadro" : "")
                + "\nTeselas descargadas: " + okCount + " · en caché: " + cached
                + "\nErrores seguidos: " + netErrors + "\nÚltimo error: " + lastError
                + "\n\nFuentes probadas:" + sources()
                + "\n" + Net.initInfo + "\nAndroid " + android.os.Build.VERSION.RELEASE + " (API " + android.os.Build.VERSION.SDK_INT + ")";
    }
    static volatile boolean netOffline;
    public boolean offline() { return netErrors >= 3; }
    static boolean isOffline() { return netOffline; }

    private static String sources() {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < URLS.length; i++) {
            if (URLS[i].length() == 0) continue;
            b.append("\n• ").append(NAMES[i]).append(": ").append(ERR[i] == null ? "sin probar" : ERR[i]);
        }
        return b.toString();
    }

    private static String shortErr(Throwable e) {
        String m = String.valueOf(e.getMessage());
        if (m.contains("handshake") || m.contains("SSL")) return "cifrado no compatible";
        if (m.startsWith("HTTP")) return m;
        if (e instanceof java.net.UnknownHostException) return "sin internet / DNS";
        if (e instanceof java.net.SocketTimeoutException) return "tiempo agotado";
        if (e instanceof java.security.cert.CertificateException || m.contains("Certificate") || m.contains("Trust")) return "certificado";
        return e.getClass().getSimpleName();
    }

    public void setPosition(double la, double lo, float br, float speedKmh) {
        long now = SystemClock.uptimeMillis();
        step(now);
        boolean snap = Double.isNaN(dLat) || now - lastFixAt > 5000
                || Math.abs(la - dLat) > 0.003 || Math.abs(lo - dLon) > 0.003;   // ~300 m: salto, no movimiento
        tLat = la;
        tLon = lo;
        if (!Float.isNaN(br)) tBr = br;
        if (snap) {
            dLat = aLat = la; dLon = aLon = lo; dBr = aBr = tBr;
            aDur = 1;
        } else {
            aLat = dLat; aLon = dLon; aBr = Float.isNaN(dBr) ? tBr : dBr;
            // la animación dura lo que tardó en llegar esta lectura: así la flecha llega justo cuando llega la siguiente
            aDur = Math.max(300, Math.min(1500, now - lastFixAt));
        }
        aStart = now;
        lastFixAt = now;
        lastKmh = speedKmh;
        // si la posición saltó (primera lectura, sin GPS un rato) el zoom también va directo
        if (!userZoom && !exploring) zoomTo(autoLevel(speedKmh), !snap);
        trimDisk();
        invalidate();
    }

    /**
     * Zoom según la velocidad: 17 en ciudad, 16 desde 35 km/h y 15 desde 70. Para volver a acercar hay que bajar de
     * 30 y 65 (5 km/h menos): así, andando justo alrededor de un límite (35 en ciudad), el zoom no va y viene.
     */
    /** Sport Cockpit: en el círculo de «Cabina» el zoom automático va un nivel más lejos (se ven más calles). */
    private int zoomBias;
    void setZoomBias(int b) {
        if (b == zoomBias) return;
        zoomBias = b;
        if (!userZoom && !exploring && !Double.isNaN(tLat)) { zoomTo(autoLevel(lastKmh), true); invalidate(); }
    }

    private int autoLevel(float kmh) {
        int near, far;
        if (speedZoom == 2) { near = far = 17; }                     // 2.49: «Nunca»: siempre cerca
        else if (speedZoom == 0 && compact()) {
            // 2.49 (Andrés, Picanto): en un recuadro de mapa pequeño o en 3D, alejar a 15 deja las calles ilegibles; aquí
            // solo se aleja un nivel y desde 80 km/h (vuelve bajo 75)
            near = kmh > 80 ? 16 : 17;
            far = kmh > 75 ? 16 : 17;
        } else {
            near = kmh > 70 ? 15 : kmh > 35 ? 16 : 17;   // lo más cerca que puede estar a esta velocidad
            far = kmh > 65 ? 15 : kmh > 30 ? 16 : 17;    // lo más lejos (con el margen); entre los dos, se queda
        }
        near += zoomBias; far += zoomBias;
        return Math.max(far, Math.min(zoom, near));
    }

    /** 2.49: «Alejar con la velocidad»: 0 = automático (menos en mapas pequeños o 3D), 1 = siempre (como antes), 2 = nunca. */
    static int speedZoom;

    /** ¿Recuadro de mapa pequeño (en unidades de la pantalla de 1024×600) o vista 3D? */
    boolean compact() {
        float w = getWidth() / s, h = getHeight() / s;
        return tilt3d || (w > 0 && h > 0 && (h < 380 || w < 520));
    }

    /** Vuelve a calcular el zoom automático (cambió la opción o el 2D/3D). */
    void refreshAutoZoom() {
        if (!userZoom && !exploring && !Double.isNaN(tLat)) { zoomTo(autoLevel(lastKmh), true); invalidate(); }
    }

    /** Va al nivel z: con anim, desde el zoom que se ve ahora (también si iba a medio camino); si no, de golpe. */
    private void zoomTo(int z, boolean anim) {
        if (z == zoom && (anim || zv == z)) return;   // ya va hacia ahí: no se reinicia (el GPS llama cada segundo)
        long now = SystemClock.uptimeMillis();
        stepZoom(now);
        zoom = z;
        zFrom = anim ? zv : z;
        if (!anim) zv = z;
        zStart = now;
        lastLv = fadeLv = -1;
        invalidate();
    }

    /** Calcula el zoom que se ve ahora. Devuelve true si todavía va en camino. */
    private boolean stepZoom(long now) {
        if (zv == zoom) return false;
        float t = Math.min(1f, Math.max(0f, (now - zStart) / (float) ZOOM_MS));
        zv = t >= 1f ? zoom : zFrom + (zoom - zFrom) * t * t * (3 - 2 * t);   // arranca y frena suave
        return zv != zoom;
    }

    /** Calcula la posición que se muestra ahora. Devuelve true si todavía va en camino. */
    private boolean step(long now) {
        if (Double.isNaN(tLat)) return false;
        float f = Math.min(1f, Math.max(0f, (now - aStart) / (float) aDur));
        dLat = aLat + (tLat - aLat) * f;
        dLon = aLon + (tLon - aLon) * f;
        if (!Float.isNaN(tBr)) {
            if (Float.isNaN(aBr)) aBr = tBr;
            float d = ((tBr - aBr) % 360 + 540) % 360 - 180;     // giro más corto
            dBr = aBr + d * f;
        }
        return f < 1f;
    }

    private boolean userZoom;
    /** true: el mapa gira según la dirección del carro (arriba = hacia donde vas). false: norte arriba. */
    static boolean headingUp;

    // ── Posición del carro «Abajo» (#68) ──
    // Con el mapa según tu dirección (con ruta o, desde 2.47.2 por el #124, sin ella), el carro baja hasta ~78 % de lo que
    // se ve del mapa (sin el panel de abajo ni el letrero de la guía arriba): se ve más camino por delante que por detrás.
    // Con norte arriba queda donde estuvo siempre (con norte arriba «adelante» puede ser cualquier lado); en «Explorar», como
    // siempre. Con «Centro», todo como antes. Al empezar o terminar la ruta, o al abrir o cerrar el panel, el carro se
    // desliza a su nuevo sitio.
    static boolean carLow;
    private static final float LOW_AT = 0.78f;
    private float coverB, lowY = -1;
    private long lowAt;
    private boolean lowMoving;   // todavía deslizándose: hace falta otro cuadro
    private boolean holdLow;     // ruta recién empezada sin seguir al carro: la altura queda quieta hasta autoZoom()

    /**
     * Main: al empezar una ruta explorando o con zoom a mano, la altura del carro queda quieta para que la vista no se
     * mueva; baja («Abajo») recién cuando vuelve a «Seguir» (autoZoom).
     */
    void holdLow(boolean hold) {
        holdLow = hold;
        invalidate();
    }

    /** Main: px de abajo del mapa que tapa el panel (Android Auto/CarPlay, o el reproductor y el clima de Carbono). */
    void setBottomCover(float px) {
        coverB = px;
        invalidate();
    }

    /** Altura del carro en pantalla con «Abajo»; cy0 = la de siempre (nunca sube más que ella). */
    private float lowCy(float cy0, boolean low, float h, long now) {
        float t = cy0;
        if (low) {
            float cover = Math.max(coverB, fadeEdge == 2 ? fadeLen * 0.5f : 0);   // Cobalto vertical: se difumina abajo
            float top = 84 * s, bottom = h - cover;   // arriba, el letrero de la guía
            float floor = h - 40 * s;
            // 2.50 r3: en Sport Cockpit lo que se ve es el hueco (el círculo de Cabina o la píldora de Mapa), no toda la
            // vista: antes, en Cabina, el carro bajaba hasta el borde del círculo y quedaba detrás de la atribución
            if (focusOn) { top = Math.max(top, fT); bottom = Math.min(bottom, fB); floor = Math.min(floor, fB - 40 * s); }
            t = Math.max(cy0, Math.min(top + (bottom - top) * LOW_AT, floor));
            // 2.50 (Andrés, Picanto con Cobalto): con «Nombre de la calle», el carro baja solo hasta donde la píldora todavía
            // cabe DEBAJO de él. Antes no cabía (el difuminado de abajo le quita sitio), saltaba encima del carro y tapaba el
            // cruce de la cuadra siguiente: el globito de esa calle no encontraba lugar y no salía o se iba enseguida.
            if (roadLabel) {
                float rb = roadBottom(h), lim = rb - ROAD_BELOW - ROAD_PH;
                if (lim >= cy0) t = Math.max(cy0, Math.min(t, lim));
                else {
                    // 2.50 r3: ni en su sitio de siempre cabe la píldora debajo (panel de Android Auto abierto en un mapa bajo,
                    // como el de Aurora): el carro sube lo justo para que la píldora vaya debajo y no tape los globitos de
                    // adelante, pero no más arriba del primer tercio de lo que se ve; si ni así cabe, se queda donde siempre
                    float vTop = focusOn ? fT : 0, minT = vTop + (rb + 6 * s - vTop) * 0.3f;
                    if (Nav.active != null) minT = Math.max(minT, 114 * s);   // debajo del letrero de la guía
                    t = lim >= minT ? lim : cy0;
                }
            }
            else t = Math.max(cy0, Math.min(t, roadBottom(h) - 20 * s));   // sin píldora: la flecha tampoco queda tapada
        }
        if (holdLow && lowY >= 0) t = lowY;   // esperando a autoZoom(): la vista no se mueve hasta que vuelve a seguir
        if (lowY < 0) lowY = t;
        else {   // deslizar: tras un rato sin dibujar, se cuenta como un cuadro (empieza a moverse desde donde estaba)
            long dt = Math.min(50, Math.max(0, now - lowAt));
            lowY += (t - lowY) * (1f - (float) Math.exp(-dt / 110.0));
            if (Math.abs(t - lowY) < 0.5f) lowY = t;
        }
        lowAt = now;
        lowMoving = lowY != t;
        return lowY;
    }

    /** Toque: cambia el nivel de zoom (14→17). */
    public void cycleZoom() {
        userZoom = true;
        zoom = zoom >= 17 ? 14 : zoom + 1;
        keepZoom(zoom);
        invalidate();
    }

    /** Acercar (+1) o alejar (-1) con los botones del mapa (Faro y Carbono, y los de «Explorar»). */
    void zoomBy(int d) {
        if (exploring) { lastTouch = SystemClock.uptimeMillis(); zoom = Math.max(MINZ, Math.min(maxZoom(), zoom + d)); invalidate(); return; }
        userZoom = true; zoomTo(Math.max(11, Math.min(18, zoom + d)), true);
        keepZoom(zoom);
    }

    /** Recuerda el zoom elegido a mano (-1: vuelve al zoom automático según la velocidad). */
    private void keepZoom(int z) {
        try { getContext().getSharedPreferences("launcher", 0).edit().putInt("map_zoom_kept", z).apply(); } catch (Throwable ignored) { }
    }

    /**
     * Botón de centrar (Faro y Carbono) y al empezar una ruta (backToCar): vuelve a «Seguir» y al zoom según la
     * velocidad (el que tendría ahora, aunque antes se hubiera alejado o acercado a mano; se desliza hasta él).
     */
    void autoZoom() {
        holdLow = false;   // con «Abajo», el carro baja ahora, al volver a seguirlo
        if (exploring) follow();
        userZoom = false;
        keepZoom(-1);   // el botón de centrar vuelve al zoom automático a propósito
        userRot = 0;    // y al norte arriba (o al rumbo, con «Según tu dirección»)
        zoomTo(hasFix() ? autoLevel(lastKmh) : 16, true);
    }

    /** true si la vista sigue al carro con el zoom según la velocidad (ni explorando ni con zoom a mano). */
    boolean isFollowing() { return !exploring && !userZoom; }

    // ── Vuelta suave al carro al empezar una ruta ──
    // Explorando cerca del carro (p. ej. alejado para elegir el destino con el toque largo), la vista vuelve a él
    // deslizándose en BACK_MS (posición, giro y altura; el zoom en ZOOM_MS) en vez de saltar. Lejos (más de dos pantallas
    // o muchos niveles de zoom) salta como follow(): por el camino no habría teselas. El botón de centrar y la vuelta
    // sola de «Explorar» siguen saltando como siempre.
    private static final int BACK_MS = 500;
    private boolean backing;
    private double backX, backY;   // desfase vista − carro al empezar, en Mercator (0..1)
    private float backBr, backCy;  // giro de la vista respecto al rumbo y altura del centro, al empezar
    private long backAt;

    /** Main, al empezar una ruta: como autoZoom(), pero explorando cerca del carro vuelve a él deslizándose. */
    void backToCar() {
        // con zoom elegido a mano, empezar una ruta ya no lo cambia: solo vuelve a seguir al carro
        if (exploring ? savedUserZoom : userZoom) { if (exploring) follow(); return; }
        if (!exploring || Double.isNaN(dLat)) { autoZoom(); return; }
        double ox = eX - wx(dLon), oy = eY - wy(dLat);
        ox -= Math.floor(ox + 0.5);   // por el camino corto (el mundo da la vuelta)
        int z0 = zoom;
        double px = Math.hypot(ox, oy) * 256 * s * (1 << z0);   // a cuántos px del centro estaba el carro
        autoZoom();
        if (px > 2 * Math.max(getWidth(), getHeight()) || Math.abs(zoom - z0) > 5) return;   // lejos: de golpe
        long now = SystemClock.uptimeMillis();
        zFrom = zv = z0; zStart = now; lastLv = fadeLv = -1;   // el zoom, desde el que se exploraba
        backX = ox; backY = oy;
        backBr = Float.isNaN(dBr) ? 0 : ((userRot - dBr) % 360 + 540) % 360 - 180;   // explorando, con el giro de los dedos
        backCy = getHeight() / 2f;
        lowY = -1;   // «Abajo»: la altura final ya; el deslizamiento lo lleva backCy
        backing = true;
        backAt = now;
        invalidate();
    }

    // ── «Navegar hasta aquí» (toque largo) ──
    private float pressX, pressY;
    // la vista tal como se dibujó por última vez (para pasar un punto de la pantalla a coordenadas)
    private double viewFx, viewFy;
    private int viewN = 1;
    private float viewTs = 1, viewCx, viewCy = -1, viewBr, viewPinch = 1f, viewPX, viewPY;
    private boolean viewRot;
    // alfiler del punto elegido (mientras se pregunta si navegar hasta allí)
    private double pinLat = Double.NaN, pinLon;
    private final Paint pinPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path pinPath = new Path();
    private final RectF rf = new RectF();

    /** Dónde fue el último toque largo, en px de la vista. */
    float pressX() { return pressX; }
    float pressY() { return pressY; }

    /** Coordenadas {lat, lon} del último toque largo; null si el mapa aún no se dibujó. */
    double[] pressedLatLon() { return latLonAt(pressX, pressY); }

    /** Coordenadas {lat, lon} del punto (x, y) de la vista tal como se dibujó por última vez (zoom, giro, pellizco). */
    double[] latLonAt(float x, float y) {
        if (viewCy < 0) return null;
        if (viewPinch != 1f) {   // pellizco en curso: se deshace la escala
            x = viewPX + (x - viewPX) / viewPinch;
            y = viewPY + (y - viewPY) / viewPinch;
        }
        if (viewTilt) {   // vista inclinada: el punto de la pantalla, llevado al plano del mapa
            float[] pt = {x, y};
            tiltInv.mapPoints(pt);
            x = pt[0]; y = pt[1];
        }
        double dx = x - viewCx, dy = y - viewCy;
        if (viewRot) {   // el mapa está girado -viewBr alrededor del centro: se deshace el giro
            double r = Math.toRadians(viewBr), cos = Math.cos(r), sin = Math.sin(r);
            double ux = dx * cos - dy * sin, uy = dx * sin + dy * cos;
            dx = ux;
            dy = uy;
        }
        double mx = (viewFx + dx / viewTs) / viewN, my = Math.max(0, Math.min(1, (viewFy + dy / viewTs) / viewN));
        mx -= Math.floor(mx);
        return new double[]{lat(my), lon(mx)};
    }

    /** Muestra el alfiler en (lat, lon); NaN lo quita. */
    void setPin(double lat, double lon) {
        pinLat = lat;
        pinLon = lon;
        invalidate();
    }

    // ───────────────────────── «Explorar» ─────────────────────────

    boolean isExploring() { return exploring; }

    /** Faro y Carbono traen sus propios botones de zoom y de centrar: el mapa no dibuja los suyos. */
    void setOwnButtons(boolean own) { ownButtons = own; invalidate(); }

    /** Sin carrusel, arrastrar el mapa también entra a «Explorar»; en el carrusel, arrastrar de lado cambia de página. */
    void setDragExplores(boolean on) { dragExplores = on; }

    /**
     * Lo que tapan otras cosas del tema (px), para ubicar los botones de «Explorar»: arriba, abajo (el panel de Android
     * Auto y CarPlay) y el botón redondo del navegador (lado, dónde empieza y el ancho que ocupa con su margen).
     */
    void setControlsInset(float top, float bottom, int navSide, float navTop, float navReserve) {
        ctlTop = top; ctlBottom = bottom; this.navSide = navSide; navTopY = navTop; this.navReserve = navReserve;
        invalidate();
    }

    /** Entra a «Explorar» desde donde está el carro (sin ubicación todavía no hay nada que explorar). */
    void explore() {
        if (exploring) return;
        double la = !Double.isNaN(dLat) ? dLat : tLat, lo = !Double.isNaN(dLon) ? dLon : tLon;
        if (Double.isNaN(la)) return;
        eX = wx(lo); eY = wy(la);
        if (headingUp && !Float.isNaN(dBr)) userRot = dBr;   // explorando, el mapa no salta al norte: queda como iba
        savedZoom = zoom; savedUserZoom = userZoom;
        exploring = true;
        lastTouch = SystemClock.uptimeMillis();
        ui.removeCallbacks(returnCheck);
        ui.postDelayed(returnCheck, 1000);
        if (exploreListener != null) exploreListener.onExplore(true);
        invalidate();
    }

    /** Vuelve a «Seguir»: centrado en el carro y con el zoom que tenía antes de explorar. */
    void follow() {
        if (!exploring) return;
        exploring = false;
        pinch = 1f;
        if (headingUp) userRot = 0;   // siguiendo «Según tu dirección» manda el rumbo del carro
        zoom = savedZoom; userZoom = savedUserZoom;
        zv = zFrom = zoom; lastLv = fadeLv = -1;   // la vista salta al carro: el zoom también, sin deslizarse
        ui.removeCallbacks(returnCheck);
        if (exploreListener != null) exploreListener.onExplore(false);
        invalidate();
    }

    private final Runnable returnCheck = new Runnable() { public void run() {
        if (!exploring) return;
        Speed sp = speedSrc;
        float v = sp != null ? sp.kmh() : Float.NaN;
        if (!Float.isNaN(v) && v > 5 && SystemClock.uptimeMillis() - lastTouch > RETURN_MS) { follow(); return; }
        ui.postDelayed(this, 1000);
    }};

    @Override protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        ui.removeCallbacks(returnCheck);
    }

    private int maxZoom() {
        OfflineMap fm = netFirst() ? null : fileMap;
        if (fm != null && (exploring ? fm.contains(lat(eY), lon(eX)) : !Double.isNaN(dLat) && fm.contains(dLat, dLon))) return 18;
        return MAXZ[provider];
    }

    static double wx(double lon) { return (lon + 180.0) / 360.0; }
    static double wy(double lat) {
        double r = Math.toRadians(Math.max(-85.0511, Math.min(85.0511, lat)));
        return (1.0 - Math.log(Math.tan(r) + 1.0 / Math.cos(r)) / Math.PI) / 2.0;
    }
    static double lon(double x) { return x * 360.0 - 180.0; }
    static double lat(double y) { return Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * y)))); }

    /** Mueve el centro explorado (px de pantalla, en el sentido contrario al dedo). */
    private void pan(float dx, float dy) {
        if (userRot != 0) {   // el mapa está girado: el movimiento del dedo, llevado al mapa sin girar
            double r = Math.toRadians(userRot), cos = Math.cos(r), sin = Math.sin(r);
            float ux = (float) (dx * cos - dy * sin), uy = (float) (dx * sin + dy * cos);
            dx = ux; dy = uy;
        }
        double k = 256 * s * (double) (1 << zoom) * pinch;
        eX += dx / k; eY += dy / k;
        eX -= Math.floor(eX);
        eY = Math.max(0, Math.min(1, eY));
        invalidate();
    }

    /** Cambia el zoom dejando quieto lo que está bajo (px, py). */
    private void zoomAt(int dz, float px, float py) {
        int nz = Math.max(MINZ, Math.min(maxZoom(), zoom + dz));
        if (nz == zoom) return;
        float cx = midX(getWidth()), cy = getHeight() / 2f;
        double k0 = 256 * s * (double) (1 << zoom), k1 = 256 * s * (double) (1 << nz);
        double ox = px - cx, oy = py - cy;
        if (userRot != 0) {   // mapa girado: el punto bajo los dedos, en el mapa sin girar
            double r = Math.toRadians(userRot), cos = Math.cos(r), sin = Math.sin(r);
            double ux = ox * cos - oy * sin, uy = ox * sin + oy * cos;
            ox = ux; oy = uy;
        }
        double wxp = eX + ox / k0, wyp = eY + oy / k0;
        eX = wxp - ox / k1; eY = wyp - oy / k1;
        eX -= Math.floor(eX);
        eY = Math.max(0, Math.min(1, eY));
        zoom = nz;
        invalidate();
    }

    /** Termina el pellizco: queda en el zoom entero más cercano. */
    private void endPinch() {
        if (pinch == 1f) return;
        int dz = pinch >= 1.41f ? 1 : pinch <= 0.71f ? -1 : 0;
        float p = pinch;
        pinch = 1f;
        if (dz != 0) zoomAt(dz, pinchX, pinchY);
        else invalidate();
        if (p != 1f) lastTouch = SystemClock.uptimeMillis();
    }

    private void initGestures() {
        gd = new GestureDetector(getContext(), new GestureDetector.SimpleOnGestureListener() {
            @Override public boolean onDown(MotionEvent e) { return true; }
            @Override public boolean onSingleTapConfirmed(MotionEvent e) { if (!exploring) explore(); return true; }
            @Override public boolean onDoubleTap(MotionEvent e) {
                if (!exploring) explore();
                if (exploring) zoomAt(1, e.getX(), e.getY());
                return true;
            }
            @Override public boolean onScroll(MotionEvent a, MotionEvent b, float dx, float dy) {
                if (sgd != null && sgd.isInProgress()) return true;
                if (!exploring) {
                    if (!dragExplores) return false;
                    explore();
                    if (!exploring) return false;
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                }
                pan(dx, dy);
                return true;
            }
            @Override public void onLongPress(MotionEvent e) {
                if (sgd != null && sgd.isInProgress()) return;
                pressX = e.getX(); pressY = e.getY();   // para «Navegar hasta aquí» (Main)
                performLongClick();
            }
        });
        gd.setIsLongpressEnabled(true);
        sgd = new ScaleGestureDetector(getContext(), new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override public boolean onScaleBegin(ScaleGestureDetector d) {
                if (!exploring) explore();
                if (!exploring) return false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                pinchX = d.getFocusX(); pinchY = d.getFocusY(); pinch = 1f;
                return true;
            }
            @Override public boolean onScale(ScaleGestureDetector d) {
                pinch *= d.getScaleFactor();
                int mz = maxZoom();
                // pasa de zoom entero sobre la marcha: la escala queda entre 0,5 y 2 (pocas teselas a la vez)
                while (pinch >= 2f && zoom < mz) { zoomAt(1, pinchX, pinchY); pinch /= 2f; }
                while (pinch <= 0.5f && zoom > MINZ) { zoomAt(-1, pinchX, pinchY); pinch *= 2f; }
                if (zoom >= mz) pinch = Math.min(pinch, 1.25f);
                if (zoom <= MINZ) pinch = Math.max(pinch, 0.8f);
                lastTouch = SystemClock.uptimeMillis();
                invalidate();
                return true;
            }
            @Override public void onScaleEnd(ScaleGestureDetector d) { endPinch(); }
        });
    }

    private int hitButton(float x, float y) {
        if (!exploring || ownButtons) return -1;
        float pad = 6 * s;
        for (int i = 0; i < btn.length; i++) {
            RectF r = btn[i];
            if (x >= r.left - pad && x <= r.right + pad && y >= r.top - pad && y <= r.bottom + pad) return i;
        }
        return -1;
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (gd == null) initGestures();
        int a = e.getActionMasked();
        lastTouch = SystemClock.uptimeMillis();
        // explorando, el carrusel no se lleva el arrastre (el mapa se mueve con el dedo)
        if (a == MotionEvent.ACTION_DOWN && exploring && getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
        if (a == MotionEvent.ACTION_DOWN) { pressedBtn = hitButton(e.getX(), e.getY()); if (pressedBtn >= 0) { invalidate(); return true; } }
        if (pressedBtn >= 0) {
            if (a == MotionEvent.ACTION_UP && hitButton(e.getX(), e.getY()) == pressedBtn) {
                if (pressedBtn == 0) zoomBy(1); else if (pressedBtn == 1) zoomBy(-1); else follow();
            }
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) { pressedBtn = -1; invalidate(); }
            return true;
        }
        sgd.onTouchEvent(e);
        gd.onTouchEvent(e);
        twist(e, a);
        if ((a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) && !sgd.isInProgress()) endPinch();
        return true;
    }

    /**
     * Giro con dos dedos. Empieza al girar más de 12° (así un pellizco no gira el mapa sin querer), entra a «Explorar»
     * como el pellizco y gira alrededor del centro de la vista. Al soltar cerca del norte (±10°) se endereza.
     */
    private void twist(MotionEvent e, int a) {
        if (e.getPointerCount() < 2) {
            if (twisting && (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL || a == MotionEvent.ACTION_POINTER_UP)) endTwist();
            return;
        }
        float ang = (float) Math.toDegrees(Math.atan2(e.getY(1) - e.getY(0), e.getX(1) - e.getX(0)));
        if (a == MotionEvent.ACTION_POINTER_DOWN && e.getPointerCount() == 2) {
            twisting = false; twistA0 = ang; twistRot0 = userRot;
            return;
        }
        if (a == MotionEvent.ACTION_POINTER_UP) { if (twisting) endTwist(); return; }
        if (a != MotionEvent.ACTION_MOVE) return;
        float d = ((ang - twistA0) % 360 + 540) % 360 - 180;
        if (!twisting) {
            if (Math.abs(d) < 12f) return;
            if (!exploring) explore();
            if (!exploring) return;
            if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
            twisting = true;
            twistA0 = ang; twistRot0 = userRot; d = 0;   // sin salto: gira desde aquí
        }
        userRot = ((twistRot0 - d) % 360 + 360) % 360;   // los dedos giran a la derecha → el mapa gira a la derecha
        lastTouch = SystemClock.uptimeMillis();
        invalidate();
    }

    private void endTwist() {
        twisting = false;
        if (userRot < 10f || userRot > 350f) userRot = 0;
        lastTouch = SystemClock.uptimeMillis();
        invalidate();
    }

    /** Botones de «Explorar» (+, −, centrar), a la derecha y antes del difuminado de Cobalto. */
    private void drawButtons(Canvas c, float w, float h) {
        if (!exploring || ownButtons) return;
        float b = 40 * s, gap = 8 * s, total = 3 * b + 2 * gap;
        // Cobalto (el mapa se difumina a la derecha): a la izquierda, para no tapar la flecha del carro
        boolean left = fadeEdge == 1 && fadeLen > 0;
        int side = left ? -1 : 1;
        float edge = left ? 12 * s : w - 12 * s;          // borde exterior de la columna
        float top = ctlTop + 8 * s, bottom = h - ctlBottom - 8 * s;
        if (fadeEdge == 2 && fadeLen > 0) bottom = Math.min(bottom, h - fadeLen * 0.6f);
        boolean navHere = navSide == side && navTopY >= 0;
        float above = navHere ? Math.min(bottom, navTopY - 8 * s) : bottom;
        float x0, y0;
        boolean row = false;
        if (above - top >= total) { x0 = edge; y0 = top + (above - top - total) / 2f; }
        else if (navHere && bottom - top >= total) { x0 = edge - side * navReserve; y0 = top + (bottom - top - total) / 2f; }
        else {
            // tarjeta baja (Aurora): en fila, arriba, corrida al lado del botón del navegador si quedaría a su altura
            row = true;
            y0 = top;
            x0 = navHere && navTopY < y0 + b + 8 * s ? edge - side * navReserve : edge;
        }
        for (int i = 0; i < 3; i++) {
            float bx = row ? x0 - side * i * (b + gap) : x0, by = row ? y0 : y0 + i * (b + gap);
            if (side > 0) btn[i].set(bx - b, by, bx, by + b); else btn[i].set(bx, by, bx + b, by + b);
        }
        btnBg.setColor(MapStyle.panel(Main.MAP_LIGHT));
        int fg = Main.MAP_LIGHT ? 0xFF1A1D24 : 0xFFFFFFFF;
        btnFg.setStrokeWidth(2.4f * s);
        btnFg.setStrokeCap(Paint.Cap.ROUND);
        for (int i = 0; i < 3; i++) {
            RectF r = btn[i];
            btnBg.setAlpha(pressedBtn == i ? 150 : 255);
            c.drawRoundRect(r, b / 2, b / 2, btnBg);
            float mx = r.centerX(), my = r.centerY(), l = 8 * s;
            btnFg.setColor(i == 2 ? Main.RED : fg);
            btnFg.setStyle(Paint.Style.STROKE);
            if (i < 2) {
                c.drawLine(mx - l, my, mx + l, my, btnFg);
                if (i == 0) c.drawLine(mx, my - l, mx, my + l, btnFg);
            } else {
                c.drawCircle(mx, my, 7 * s, btnFg);
                c.drawLine(mx, my - 11 * s, mx, my - 8 * s, btnFg);
                c.drawLine(mx, my + 8 * s, mx, my + 11 * s, btnFg);
                c.drawLine(mx - 11 * s, my, mx - 8 * s, my, btnFg);
                c.drawLine(mx + 8 * s, my, mx + 11 * s, my, btnFg);
                btnFg.setStyle(Paint.Style.FILL);
                c.drawCircle(mx, my, 3 * s, btnFg);
            }
        }
    }

    /** Pruebas: fija el zoom (14–18), de golpe para que la captura salga ya en ese nivel. */
    void setZoom(int z) { userZoom = true; zoomTo(Math.max(10, Math.min(18, z)), false); }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        boolean bd = syncBackdrop();
        if (bd) c.drawRect(0, 0, w, h, back);
        else c.drawColor(MapStyle.background(Main.MAP_LIGHT));
        long now = SystemClock.uptimeMillis();
        if (!snapping) drawSeq++;
        if (!snapping && lastDrawAt > 0 && now - lastDrawAt < 250) {   // cuadro seguido del anterior: cuenta para la fluidez
            int k = viewTilt ? 1 : 0;
            fpsMs[k] += now - lastDrawAt; fpsN[k]++;
            if (fpsN[k] > 600) { fpsMs[k] /= 2; fpsN[k] /= 2; }
        }
        if (!snapping) lastDrawAt = now;
        boolean moving = step(now);
        final boolean ex = exploring;
        if (ex) { zv = zFrom = zoom; fadeLv = -1; backing = false; }   // explorando, el zoom cambia de golpe como siempre
        boolean wasZooming = zv != zoom;
        boolean zooming = stepZoom(now), fading = false;
        viewCy = -1;

        if (ex || !Double.isNaN(dLat)) {
            OfflineMap fm = netFirst() ? null : fileMap;   // 2.49: con el interruptor y con internet, el mapa de internet
            int mz = maxZoom();
            if (zoom > mz) {
                zoom = mz;
                zFrom = zv = Math.min(zv, zoom);   // sigue desde lo que se ve, sin pasar del máximo de la fuente
                zStart = now;
                zooming = zv != zoom;
            }
            // nivel de las teselas: mientras cambia el zoom, el del lado de donde se viene (al acercar, el de abajo
            // agrandado hasta 2×; al alejar, el de arriba achicado hasta ½), que son las que ya están y se ven nítidas.
            // Las del nivel nuevo se piden aparte (prefetch) y se ven al terminar.
            int lv = zv > zoom ? (int) Math.ceil(zv - 0.001f) : (int) Math.floor(zv + 0.001f);
            boolean ask = !zooming;
            if (zooming) lastLv = lv;
            else if (wasZooming) {   // acaba de llegar: lo que se veía se desvanece encima
                fadeLv = lastLv != zoom && tile.getAlpha() == 255 ? lastLv : -1;
                fadeAt = now;
            }
            int n = 1 << lv;
            // volviendo al carro deslizándose (backToCar): bk va de 1 (lo que se exploraba) a 0 (el carro)
            float bk = 0;
            if (backing) {
                float t = (now - backAt) / (float) BACK_MS;
                if (t >= 1f) backing = false;
                else bk = 1 - t * t * (3 - 2 * t);
            }
            double fx, fy;
            if (ex) { fx = eX * n; fy = eY * n; }
            else {
                fx = ((dLon + 180.0) / 360.0 + backX * bk) * n;
                double latR = Math.toRadians(dLat);
                fy = ((1.0 - Math.log(Math.tan(latR) + 1.0 / Math.cos(latR)) / Math.PI) / 2.0 + backY * bk) * n;
            }
            float ts = 256 * s * (float) Math.pow(2, zv - lv);   // tamaño de tesela en pantalla
            boolean headRot = !ex && headingUp && !Float.isNaN(dBr);
            boolean rot = headRot || userRot != 0;                 // explorando o con «Norte arriba»: el giro de los dedos
            float mapBr = headRot ? dBr + backBr * bk : userRot;   // al volver al carro, el giro también se desliza
            float hb = h - padB;   // Cristal en vertical: el panel tapa la parte de abajo
            float cx = midX(w), cy = ex ? h / 2f : Nav.active != null ? (rot ? hb * 0.54f : hb * 0.50f) : hb * (padB > 0 ? 0.56f : 0.42f);
            if (focusOn && !ex) {
                float fh = fB - fT;
                cx = (fL + fR) / 2f;
                cy = fT + (Nav.active != null ? (rot ? fh * 0.54f : fh * 0.50f) : fh * 0.46f);
            }
            // eligiendo entre varias rutas (Nav.altRoutes) todavía no se navega: el carro baja al elegir una
            // 2.47.2 (#124): también sin ruta, manejando con el mapa según tu dirección (antes solo navegando)
            // 2.50 (#124, fotos de animatrix999): también parado al encender, antes del primer rumbo del GPS (sin rumbo el
            // mapa queda con el norte arriba, pero el carro ya baja: antes se quedaba en el centro hasta empezar a andar)
            if (carLow && !ex) cy = lowCy(cy, headingUp && Nav.altRoutes == null, h, now);
            // 2.43 (#62): vista inclinada solo siguiendo al carro (explorando, plana al instante: el dedo mueve el mapa plano)
            float tv;
            if (ex) { tiltV = 0; tiltMoving = false; tv = 0; }
            else tv = stepTilt(tilt3d, now);
            boolean tilted = tv > 0.05f;
            // lo que se ve del mapa: toda la vista o, en Sport Cockpit, el hueco (círculo de Cabina o píldora de Mapa)
            float vT = focusOn ? fT : 0, vB = focusOn ? fB : h, vL = focusOn ? fL : 0, vR = focusOn ? fR : w;
            if (tilted) {
                // el carro baja (más camino por delante), pero sin meterse detrás del panel de abajo (Android Auto y
                // CarPlay, el reproductor de Carbono…): queda espacio para el nombre de la calle debajo
                float target;
                if (focusOn) target = vT + (vB - vT) * 0.64f;
                else {
                    float bot = h - coverB;   // 2.50 r3: el panel tal como está (antes, siempre como si estuviera abierto)
                    if (fadeEdge == 2 && fadeLen > 0) bot = Math.min(bot, h - fadeLen * 0.5f);
                    target = Math.min(h * 0.64f, bot * 0.74f);
                }
                // 2.50 r3: nunca tan abajo que la píldora del nombre deje de caber debajo del carro (ni la flecha quede tapada)
                target = Math.min(target, roadLabel ? roadBottom(h) - ROAD_BELOW - ROAD_PH : roadBottom(h) - 20 * s);
                cy += (Math.max(cy, target) - cy) * (tv / TILT);
            }
            if (bk > 0) cy += (backCy - cy) * bk;
            viewFx = fx; viewFy = fy; viewN = n; viewTs = ts; viewCx = cx; viewCy = cy;   // para latLonAt (toque largo)
            viewRot = rot; viewBr = mapBr;
            viewPinch = ex ? pinch : 1f; viewPX = pinchX; viewPY = pinchY;
            // pellizco en curso: lo que se ve de la pantalla, antes de la escala
            float vl = 0, vr = w, vt = 0, vb = h;
            if (ex && pinch != 1f) {
                vl = pinchX - pinchX / pinch; vr = pinchX + (w - pinchX) / pinch;
                vt = pinchY - pinchY / pinch; vb = pinchY + (h - pinchY) / pinch;
                c.save();
                c.scale(pinch, pinch, pinchX, pinchY);
            }
            viewTilt = tilted;
            if (tilted) {
                // lo que se ve de la pantalla, llevado al plano del mapa (antes del giro): un trapecio, ancho arriba
                // la cámara, a 1,2 veces el alto de lo que se ve: así la inclinación se nota igual en una vista chica
                // (el círculo de Cabina) que en una grande; nunca se ve el horizonte
                float dCam = 1.2f * (vB - vT);
                tiltMatrix(tv, cx, cy, dCam);
                tiltM.invert(tiltInv);
                quadM.set(tiltM);
                if (rot) quadM.preRotate(-mapBr, cx, cy);
                quadM.invert(quadInv);
                float qT = Math.max(vT, cy - 0.9f * dCam / (float) Math.tan(Math.toRadians(tv)));   // por debajo del horizonte
                quad[0] = vL; quad[1] = qT; quad[2] = vR; quad[3] = qT; quad[4] = vR; quad[5] = vB; quad[6] = vL; quad[7] = vB;
                quadInv.mapPoints(quad);
                quadPrep();
            }
            int tx0 = (int) Math.floor(fx + (vl - cx) / ts) - 1, tx1 = (int) Math.floor(fx + (vr - cx) / ts) + 1;
            int ty0 = (int) Math.floor(fy + (vt - cy) / ts) - 1, ty1 = (int) Math.floor(fy + (vb - cy) / ts) + 1;
            if (tilted) {
                tx0 = (int) Math.floor(fx + (qMinX - cx) / ts); tx1 = (int) Math.floor(fx + (qMaxX - cx) / ts);
                ty0 = (int) Math.floor(fy + (qMinY - cy) / ts); ty1 = (int) Math.floor(fy + (qMaxY - cy) / ts);
                c.save();
                c.concat(tiltM);
                if (rot) { c.save(); c.rotate(-mapBr, cx, cy); }
            } else if (rot) {
                // al girar hacen falta teselas en un círculo alrededor de la posición (hasta la esquina más lejana)
                float rr = (float) Math.sqrt(Math.max(cx, w - cx) * Math.max(cx, w - cx) + Math.max(cy, h - cy) * Math.max(cy, h - cy)) / ts;
                tx0 = (int) Math.floor(fx - rr); tx1 = (int) Math.floor(fx + rr);
                ty0 = (int) Math.floor(fy - rr); ty1 = (int) Math.floor(fy + rr);
                c.save();
                c.rotate(-mapBr, cx, cy);
            }
            boolean anyFile = false;
            int tiles = 0;
            String trTpl = trafficTpl();
            int trPv = trTpl != null ? trafficEpochPv() : 0;
            for (int tx = tx0; tx <= tx1; tx++) {
                for (int ty = ty0; ty <= ty1; ty++) {
                    if (ty < 0 || ty >= n) continue;
                    int wx = ((tx % n) + n) % n;
                    float left = cx + (float) ((tx - fx) * ts), top = cy + (float) ((ty - fy) * ts);
                    if (tilted && !inQuad(left + ts / 2f, top + ts / 2f, ts * 0.71f)) continue;   // fuera de lo que se ve
                    dst.set(Math.round(left), Math.round(top), Math.round(left + ts) + 1, Math.round(top + ts) + 1);
                    tiles++;
                    // explorando lejos (zoom < 9) el archivo no se dibuja: serían teselas enormes y lentas
                    boolean fromFile = fm != null && (!ex || lv >= 9) && fm.coversFast(lv, wx, ty);
                    Bitmap b = get(lv, wx, ty, fromFile ? L_FILE : L_BASE, ask);   // al cambiar el zoom, solo de memoria
                    if (b != null) {
                        tile.setFilterBitmap(rot || tilted || b.getWidth() != dst.width());
                        Paint tp = tile;
                        if (toned) { tileTone.setAlpha(tile.getAlpha()); tileTone.setFilterBitmap(tile.isFilterBitmap()); tp = tileTone; }
                        float in = shown(key(fromFile ? L_FILE : L_BASE, fromFile ? 0 : provider, lv, wx, ty), now);
                        if (in < 1f) {
                            boolean fl = tp.isFilterBitmap();
                            drawFallback(c, fm, lv, wx, ty, left, top, ts, zv > zoom);
                            int al = tp.getAlpha();
                            tp.setFilterBitmap(fl);
                            tp.setAlpha(Math.round(al * in));
                            c.drawBitmap(b, null, dst, tp);
                            tp.setAlpha(al);
                            fading = true;
                        } else c.drawBitmap(b, null, dst, tp);
                        if (trTpl != null && lv >= 11) {
                            Bitmap tr = getTraffic(lv, wx, ty, trPv, ask);
                            if (tr != null) c.drawBitmap(tr, null, dst, tile);
                        }
                        if (fromFile) anyFile = true;
                        else if (LABELS[provider] != null) {
                            Bitmap l = get(lv, wx, ty, L_LABELS, ask);
                            if (l != null) c.drawBitmap(l, null, dst, toned ? tileTone : tile);
                        }
                    } else if (!drawFallback(c, fm, lv, wx, ty, left, top, ts, zv > zoom) && !soft) {
                        c.drawLine(dst.left, dst.top, dst.right, dst.top, grid);
                        c.drawLine(dst.left, dst.top, dst.left, dst.bottom, grid);
                    }
                }
            }
            lastTiles = tiles;
            if (zooming) prefetch(fm, fx, fy, lv, cx, cy, w, h, rot || tilted);
            else if (fadeLv >= 0) {
                float t = (now - fadeAt) / (float) FADE_MS;
                if (t >= 1f) fadeLv = -1;
                else { drawOld(c, fm, fx, fy, lv, cx, cy, w, h, rot || tilted, 1f - t); fading = true; }
            }
            drawRoute(c, fx, fy, cx, cy, ts, n);
            if (!Double.isNaN(pinLat)) drawPin(c, mapX(pinLon, fx, cx, ts, n), mapY(pinLat, fy, cy, ts, n), mapBr);
            // volviendo al carro: la flecha en su sitio del mapa, dentro del giro (apunta según el rumbo)
            if (bk > 0) {   // dentro del lienzo inclinado: ya va acostada, no se aplasta otra vez
                markerInMap = true;
                drawMarker(c, mapX(dLon, fx, cx, ts, n), mapY(dLat, fy, cy, ts, n), false);
                markerInMap = false;
            }
            if (ex && !Double.isNaN(dLat)) drawMarker(c, mapX(dLon, fx, cx, ts, n), mapY(dLat, fy, cy, ts, n), false);
            if (rot) c.restore();
            if (tilted) c.restore();
            // PR #107 (a prueba): nombres del .map en la pantalla, siempre al derecho
            if (anyFile && screenLabels) {
                long lt0 = SystemClock.uptimeMillis();
                drawScreenLabels(c, bd, fx, fy, cx, cy, ts, n, lv, tx0, tx1, ty0, ty1, rot, mapBr, tilted, tv,
                    Math.max(vL, vl), Math.max(vT, vt), Math.min(vR, vr), Math.min(vB, vb), w, h);
                lblMs += SystemClock.uptimeMillis() - lt0; lblFrames++;
                if (lblFrames > 600) { lblMs /= 2; lblFrames /= 2; }
            }
            // arriba, lo lejano se desvanece hacia el fondo del mapa
            if (tilted && !bd) drawHorizon(c, vL, vT, vR, vB - vT, tv / TILT);
            if (!ex) {
                markerBase = mapBr;
                if (bk == 0) drawMarker(c, cx, cy, rot);
                if (bk == 0 && roadLabel) drawRoadName(c, cx, cy, w, h); else roadR.setEmpty();
                if (bk == 0 && crossLabels) drawCrossNames(c, fx, fy, cx, cy, ts, n, mapBr, rot, tilted, vL, vT, vR, vB, w, h, now);
            }
            if (ex && pinch != 1f) c.restore();
            if (bd) drawFade(c, w, h);
            String attr = anyFile ? I18n.t("© colaboradores de OpenStreetMap") + " · mapsforge"
                    : provider == 5 ? "© Esri, HERE, Garmin, © OpenStreetMap" : provider == 4 ? "© OpenStreetMap, SRTM · © OpenTopoMap" : I18n.t("© colaboradores de OpenStreetMap");
            float ax = w - text.measureText(attr) - 10 * s, ay = (Nav.active != null ? 96 : 14) * s;
            if (attrY >= 0 && (Nav.active == null || attrCenter)) { ax = attrCenter ? attrX - text.measureText(attr) / 2f : attrX + leftInset; ay = attrY; }
            if (bd && fadeEdge == 1 && fadeLen > 0) {
                // Cobalto: antes del difuminado (si no, queda detrás de la tarjeta del reproductor) y un poco más
                // arriba para no rozar los botones de la esquina
                ax = Math.max(12 * s, w - fadeLen * 0.72f - text.measureText(attr));
                if (Nav.active == null) ay = 13 * s;
            }
            if (attrCenter && attrMaxW > 0 && attrY >= 0 && text.measureText(attr) > attrMaxW) drawAttrFit(c, attr, ay);
            else {
                c.drawText(attr, ax, ay, text);
                attrBox.set(ax - 2 * s, ay - text.getTextSize() - 2 * s, ax + text.measureText(attr) + 2 * s, ay + 4 * s);
            }
            if (!attrCenter) attrBox.setEmpty();   // solo cuenta la centrada de Sport Cockpit (los demás temas, como siempre)
        }
        if (bd) c.drawPath(corners, back);
        else {
            corner.setColor(Main.BG);
            c.drawPath(corners, corner);
        }
        drawButtons(c, w, h);
        if (snapping) return;
        if (moving || zooming || fading || backing || (carLow && !ex && lowMoving) || tiltMoving) postInvalidateDelayed(FRAME_MS);
    }

    /**
     * Atribución centrada que no cabe en attrMaxW (2.41, Sport Cockpit con «© colaboradores de OpenStreetMap ·
     * mapsforge»): se achica hasta un 62 %; si aun así no cabe y tiene « · », va en dos líneas (la primera más
     * arriba, donde el círculo es más ancho). El tamaño de la letra se devuelve al terminar.
     */
    private void drawAttrFit(Canvas c, String attr, float ay) {
        float ts0 = text.getTextSize(), tw = text.measureText(attr);
        try {
            int cut = attr.indexOf(" · ");
            if (attrMaxW / tw < 0.8f && cut > 0) {
                String a1 = attr.substring(0, cut), a2 = attr.substring(cut + 3);
                float k = Math.max(0.62f, Math.min(1f, attrMaxW / Math.max(text.measureText(a1), text.measureText(a2))));
                text.setTextSize(ts0 * k);
                float lh = ts0 * k * 1.15f;
                float hw = Math.max(text.measureText(a1), text.measureText(a2)) / 2f;
                if (attrTopFirst) {   // arriba del círculo: la línea corta primero y la larga debajo (ay = la primera línea)
                    c.drawText(a2, attrX - text.measureText(a2) / 2f, ay, text);
                    c.drawText(a1, attrX - text.measureText(a1) / 2f, ay + lh, text);
                    attrBox.set(attrX - hw - 2 * s, ay - text.getTextSize() - 2 * s, attrX + hw + 2 * s, ay + lh + 4 * s);
                } else {
                    c.drawText(a1, attrX - text.measureText(a1) / 2f, ay - lh, text);
                    c.drawText(a2, attrX - text.measureText(a2) / 2f, ay, text);
                    attrBox.set(attrX - hw - 2 * s, ay - lh - text.getTextSize() - 2 * s, attrX + hw + 2 * s, ay + 4 * s);
                }
            } else {
                text.setTextSize(ts0 * Math.max(0.62f, attrMaxW / tw));
                float hw = text.measureText(attr) / 2f;
                c.drawText(attr, attrX - hw, ay, text);
                attrBox.set(attrX - hw - 2 * s, ay - text.getTextSize() - 2 * s, attrX + hw + 2 * s, ay + 4 * s);
            }
        } finally { text.setTextSize(ts0); }
    }

    private final Rect src = new Rect(), sub = new Rect();

    /**
     * La tesela (z, x, y) todavía no está: se dibuja con lo que ya hay en memoria, sin pedir nada. El trozo que le
     * toca de la de 1 a 3 niveles más arriba (más borrosa) y, si no hay o si se está alejando (out), encima las 4 del
     * nivel de abajo (al alejar, las que se estaban viendo: más nítidas). Así, al cambiar el zoom no aparecen cuadros
     * vacíos mientras llegan las nuevas. Devuelve false si no hay nada que dibujar.
     */
    private boolean drawFallback(Canvas c, OfflineMap fm, int z, int x, int y, float left, float top, float ts, boolean out) {
        Paint tp = tile;
        tile.setFilterBitmap(true);
        if (toned) { tileTone.setAlpha(tile.getAlpha()); tileTone.setFilterBitmap(true); tp = tileTone; }
        boolean any = false;
        for (int d = 1; d <= 3 && d <= z; d++) {
            Bitmap p = peek(fm, z - d, x >> d, y >> d);
            if (p == null) continue;
            int m = (1 << d) - 1, pw = p.getWidth() >> d, ph = p.getHeight() >> d;
            if (pw < 1 || ph < 1) continue;
            src.set((x & m) * pw, (y & m) * ph, (x & m) * pw + pw, (y & m) * ph + ph);
            c.drawBitmap(p, src, dst, tp);
            any = true;
            break;
        }
        if (any && !out) return true;
        float half = ts / 2f;
        for (int i = 0; i < 2; i++) {
            for (int j = 0; j < 2; j++) {
                Bitmap ch = peek(fm, z + 1, x * 2 + i, y * 2 + j);
                if (ch == null) continue;
                float l = left + i * half, t = top + j * half;
                sub.set(Math.round(l), Math.round(t), Math.round(l + half) + 1, Math.round(t + half) + 1);
                c.drawBitmap(ch, null, sub, tp);
                any = true;
            }
        }
        return any;
    }

    private final Rect oldDst = new Rect();

    /** Fin del cambio de zoom: las teselas del nivel fadeLv (las que se veían) encima, con opacidad a. Solo de memoria. */
    private void drawOld(Canvas c, OfflineMap fm, double fx, double fy, int lv, float cx, float cy, float w, float h, boolean rot, float a) {
        double m = Math.pow(2, fadeLv - lv), gx = fx * m, gy = fy * m;   // posición en teselas de ese nivel
        float ts = (float) (256 * s / m);
        int n = 1 << fadeLv;
        int[] r = range(gx, gy, ts, cx, cy, w, h, rot);
        Paint p = toned ? tileTone : tile;
        int alpha = p.getAlpha();
        p.setAlpha(Math.round(alpha * a));
        p.setFilterBitmap(true);
        for (int tx = r[0]; tx <= r[1]; tx++) {
            for (int ty = r[2]; ty <= r[3]; ty++) {
                if (ty < 0 || ty >= n) continue;
                Bitmap b = peek(fm, fadeLv, ((tx % n) + n) % n, ty);
                if (b == null) continue;
                float left = cx + (float) ((tx - gx) * ts), top = cy + (float) ((ty - gy) * ts);
                oldDst.set(Math.round(left), Math.round(top), Math.round(left + ts) + 1, Math.round(top + ts) + 1);
                c.drawBitmap(b, null, oldDst, p);
            }
        }
        p.setAlpha(alpha);
    }

    private final int[] rng = new int[4];

    /** Teselas que cubren la vista {x0, x1, y0, y1}, con la posición (gx, gy) en teselas de ts px en pantalla. */
    private int[] range(double gx, double gy, float ts, float cx, float cy, float w, float h, boolean rot) {
        if (viewTilt) {   // vista inclinada: el trapecio de lo que se ve (ya con el giro)
            rng[0] = (int) Math.floor(gx + (qMinX - cx) / ts); rng[1] = (int) Math.floor(gx + (qMaxX - cx) / ts);
            rng[2] = (int) Math.floor(gy + (qMinY - cy) / ts); rng[3] = (int) Math.floor(gy + (qMaxY - cy) / ts);
            return rng;
        }
        if (rot) {
            // al girar, un círculo alrededor de la posición (hasta la esquina más lejana)
            float rr = (float) Math.sqrt(Math.max(cx, w - cx) * Math.max(cx, w - cx) + Math.max(cy, h - cy) * Math.max(cy, h - cy)) / ts;
            rng[0] = (int) Math.floor(gx - rr); rng[1] = (int) Math.floor(gx + rr);
            rng[2] = (int) Math.floor(gy - rr); rng[3] = (int) Math.floor(gy + rr);
        } else {
            rng[0] = (int) Math.floor(gx - cx / ts); rng[1] = (int) Math.floor(gx + (w - cx) / ts);
            rng[2] = (int) Math.floor(gy - cy / ts); rng[3] = (int) Math.floor(gy + (h - cy) / ts);
        }
        return rng;
    }

    /** Tesela que ya está en memoria (si no está, no la pide). */
    private Bitmap peek(OfflineMap fm, int z, int x, int y) {
        boolean f = fm != null && fm.coversFast(z, x, y);
        return get(z, x, y, f ? L_FILE : L_BASE, false);
    }

    /** Mientras cambia el zoom: pide ya las teselas del nivel nuevo que se verán al terminar. */
    private void prefetch(OfflineMap fm, double fx, double fy, int lv, float cx, float cy, float w, float h, boolean rot) {
        double m = Math.pow(2, zoom - lv), gx = fx * m, gy = fy * m;   // posición en teselas del nivel nuevo
        int n = 1 << zoom;
        int[] r = range(gx, gy, 256 * s, cx, cy, w, h, rot);
        for (int tx = r[0]; tx <= r[1]; tx++) {
            for (int ty = r[2]; ty <= r[3]; ty++) {
                if (ty < 0 || ty >= n) continue;
                if (viewTilt) {
                    float ts1 = 256 * s;
                    if (!inQuad(cx + (float) ((tx - gx) * ts1) + ts1 / 2f, cy + (float) ((ty - gy) * ts1) + ts1 / 2f, ts1 * 0.71f)) continue;
                }
                int wx = ((tx % n) + n) % n;
                boolean f = fm != null && fm.coversFast(zoom, wx, ty);
                get(zoom, wx, ty, f ? L_FILE : L_BASE, true);
                if (!f && LABELS[provider] != null) get(zoom, wx, ty, L_LABELS, true);
            }
        }
    }

    // trapecio de lo que se ve con la vista inclinada, en coordenadas de dibujo antes del giro (4 puntos x,y)
    private final android.graphics.Matrix quadM = new android.graphics.Matrix(), quadInv = new android.graphics.Matrix();
    private final float[] quad = new float[8];
    private float qMinX, qMaxX, qMinY, qMaxY, qSign = 1;

    private void quadPrep() {
        qMinX = qMaxX = quad[0]; qMinY = qMaxY = quad[1];
        float area = 0;
        for (int i = 0; i < 4; i++) {
            float x = quad[i * 2], y = quad[i * 2 + 1];
            qMinX = Math.min(qMinX, x); qMaxX = Math.max(qMaxX, x); qMinY = Math.min(qMinY, y); qMaxY = Math.max(qMaxY, y);
            int j = (i + 1) % 4;
            area += x * quad[j * 2 + 1] - quad[j * 2] * y;
        }
        qSign = area >= 0 ? 1 : -1;
    }

    /** ¿El punto (x, y) cae dentro del trapecio, con margen m (px)? Sirve para no pedir ni dibujar teselas que no se ven. */
    private boolean inQuad(float x, float y, float m) {
        for (int i = 0; i < 4; i++) {
            int j = (i + 1) % 4;
            float ax = quad[i * 2], ay = quad[i * 2 + 1], ex = quad[j * 2] - ax, ey = quad[j * 2 + 1] - ay;
            float len = (float) Math.sqrt(ex * ex + ey * ey);
            if (len < 1e-3f) continue;
            float side = qSign * (ex * (y - ay) - ey * (x - ax)) / len;   // > 0 adentro
            if (side < -m) return false;
        }
        return true;
    }

    // ── 2.50: PR #107 de small2cats (a prueba, «Nombres siempre al derecho», apagado de fábrica) ──
    // Los nombres del mapa sin conexión se dibujan en la pantalla y no dentro de la tesela: quedan derechos y nítidos al
    // girar el mapa o inclinarlo en 3D. Cuesta algo de tiempo por cuadro: el Diagnóstico del mapa dice cuánto (ms).
    static boolean screenLabels;
    static long lblMs, lblFrames;

    /** Enciende o apaga los nombres al derecho: las teselas del .map ya dibujadas no sirven. */
    static void setScreenLabels(boolean on) {
        OfflineMap.wantPois = on;
        if (on == screenLabels) return;
        screenLabels = on;
        mem.evictAll();
        labelMem.evictAll();
        lblMs = lblFrames = 0;
        redrawAll();
    }
    private static final LruCache<Long, OfflineMap.TileLabels> labelMem = new LruCache<Long, OfflineMap.TileLabels>(128);
    private static long labelKey(int z, int x, int y) { return ((long) z << 48) | ((long) x << 24) | (long) y; }

    private static final class RoadDrawRef { OfflineMap.RoadLabel rl; float left, top; }
    private static final class PlaceDrawRef { OfflineMap.PlaceLabel pl; float sx, sy; }

    private static final java.util.Comparator<PlaceDrawRef> PLACE_CMP = new java.util.Comparator<PlaceDrawRef>() {
        public int compare(PlaceDrawRef a, PlaceDrawRef b) {
            if (a.pl.isPoi != b.pl.isPoi) return a.pl.isPoi ? 1 : -1;
            return b.pl.rank - a.pl.rank;
        }
    };
    private static final java.util.Comparator<RoadDrawRef> ROAD_CMP = new java.util.Comparator<RoadDrawRef>() {
        public int compare(RoadDrawRef a, RoadDrawRef b) { return b.rl.roadClass - a.rl.roadClass; }
    };

    private final Paint lblTxt = new Paint(Paint.ANTI_ALIAS_FLAG), lblHalo = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path lblPath = new Path();
    private final PathMeasure lblPm = new PathMeasure();
    private final RectF lblTempBox = new RectF();
    private final android.graphics.Matrix lblM = new android.graphics.Matrix();
    private final java.util.ArrayList<RectF> lblUsed = new java.util.ArrayList<RectF>(32), lblUsedPool = new java.util.ArrayList<RectF>(32);
    private int lblUsedPoolIdx;
    private final HashSet<String> lblRoadDone = new HashSet<String>(32), lblPlaceDone = new HashSet<String>(32);
    private final java.util.ArrayList<RoadDrawRef> lblRoads = new java.util.ArrayList<RoadDrawRef>(64), lblRoadPool = new java.util.ArrayList<RoadDrawRef>(64);
    private int lblRoadPoolIdx;
    private final java.util.ArrayList<PlaceDrawRef> lblPlaces = new java.util.ArrayList<PlaceDrawRef>(64), lblPlacePool = new java.util.ArrayList<PlaceDrawRef>(64);
    private int lblPlacePoolIdx;
    private float[] lblPts = new float[256];
    private final float[] lblP2 = new float[2];
    private final float[] lblPosA = new float[2], lblPosM = new float[2], lblPosB = new float[2];
    private OfflineMap.Palette lblPal;
    private int lblPalKey = -1;

    /** Del plano del mapa (como las teselas, antes del giro) a la pantalla: giro e inclinación de este cuadro. */
    private void lblMatrix(boolean rot, float mapBr, boolean tilted, float cx, float cy) {
        if (tilted) lblM.set(quadM);   // tiltM con el giro ya puesto
        else if (rot) lblM.setRotate(-mapBr, cx, cy);
        else lblM.reset();
    }

    private void drawScreenLabels(Canvas c, boolean bd, double fx, double fy, float cx, float cy, float ts, int n, int lv,
                                  int tx0, int tx1, int ty0, int ty1, boolean rot, float mapBr, boolean tilted, float tv,
                                  float vL, float vT, float vR, float vB, float w, float h) {
        lblMatrix(rot, mapBr, tilted, cx, cy);
        float padX = 12 * s, padY = 14 * s;
        float minX = vL + padX;
        float minY = Math.max(vT + padY, tilted ? vT + (vB - vT) * 0.16f : vT + padY);
        float maxX = (bd && fadeEdge == 1 && fadeLen > 0) ? Math.min(vR - padX, Math.max(minX + 40 * s, w - fadeLen * 0.52f)) : (vR - padX);
        float maxY = (bd && fadeEdge == 2 && fadeLen > 0) ? Math.min(vB - padY, Math.max(minY + 40 * s, h - fadeLen * 0.52f)) : (vB - padY);
        if (maxX <= minX || maxY <= minY) return;
        int pk = (Main.MAP_LIGHT ? 8 : 0) | (bright & 3) << 1 | MapStyle.now() << 4;
        if (lblPal == null || pk != lblPalKey) { lblPal = OfflineMap.palette(Main.MAP_LIGHT, bright, MapStyle.now()); lblPalKey = pk; }
        OfflineMap.Palette pal = lblPal;

        lblUsed.clear(); lblRoadDone.clear(); lblPlaceDone.clear(); lblRoads.clear(); lblPlaces.clear();
        lblNames.clear(); lblNameX.clear(); lblNameY.clear();
        lblPlacePoolIdx = 0; lblRoadPoolIdx = 0; lblUsedPoolIdx = 0;
        // lo que ya ocupa la pantalla: la flecha del carro
        if (!exploring) lblUsed.add(obtainUsedRect(cx - 24 * s, cy - 28 * s, cx + 24 * s, cy + 24 * s));

        for (int tx = tx0; tx <= tx1; tx++) {
            for (int ty = ty0; ty <= ty1; ty++) {
                if (ty < 0 || ty >= n) continue;
                int wx = ((tx % n) + n) % n;
                float left = cx + (float) ((tx - fx) * ts), top = cy + (float) ((ty - fy) * ts);
                if (tilted && !inQuad(left + ts / 2f, top + ts / 2f, ts * 0.71f)) continue;
                OfflineMap.TileLabels tl = labelMem.get(labelKey(lv, wx, ty));
                if (tl == null) continue;
                for (OfflineMap.PlaceLabel pl : tl.places) {
                    float ux = left + pl.x * ts, uy = top + pl.y * ts;
                    if (tilted && !inQuad(ux, uy, 0)) continue;   // detrás del horizonte
                    lblP2[0] = ux; lblP2[1] = uy;
                    lblM.mapPoints(lblP2);
                    float sx = lblP2[0], sy = lblP2[1];
                    if (sx >= minX && sx <= maxX && sy >= minY && sy <= maxY) lblPlaces.add(obtainPlaceRef(pl, sx, sy));
                }
                for (OfflineMap.RoadLabel rl : tl.roads) lblRoads.add(obtainRoadRef(rl, left, top));
            }
        }

        boolean light = Main.MAP_LIGHT;
        lblHalo.setStyle(Paint.Style.STROKE);
        lblHalo.setStrokeJoin(Paint.Join.ROUND);
        lblHalo.setStrokeCap(Paint.Cap.ROUND);
        lblHalo.setColor(pal.halo);
        lblHalo.setStrokeWidth((light ? 2.6f : 2.8f) * s * pal.hk);
        int placeColor = pal.text;
        int poiColor = (pal.text & 0x00FFFFFF) | 0xC0000000;
        java.util.Collections.sort(lblPlaces, PLACE_CMP);

        // 1. ciudades, pueblos y barrios (siempre horizontales)
        lblTxt.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        lblHalo.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        lblTxt.setColor(placeColor);
        for (int i = 0; i < lblPlaces.size(); i++) {
            PlaceDrawRef ref = lblPlaces.get(i);
            OfflineMap.PlaceLabel pl = ref.pl;
            if (pl.isPoi) break;
            if (!lblPlaceDone.add(pl.name)) continue;
            float textSize = (pl.rank >= 5 ? 14.5f : pl.rank == 4 ? 13f : pl.rank == 3 ? 11.5f : 10.5f) * s * pal.tk;
            lblTxt.setTextSize(textSize);
            lblHalo.setTextSize(textSize);
            float tw = lblTxt.measureText(pl.name);
            lblTempBox.set(ref.sx - tw * 0.5f - 3 * s, ref.sy - textSize, ref.sx + tw * 0.5f + 3 * s, ref.sy + textSize * 0.35f);
            if (lblTempBox.left < minX || lblTempBox.top < minY || lblTempBox.right > maxX || lblTempBox.bottom > maxY) continue;
            if (intersectsUsed(lblTempBox)) continue;
            c.drawText(pl.name, ref.sx - tw * 0.5f, ref.sy, lblHalo);
            c.drawText(pl.name, ref.sx - tw * 0.5f, ref.sy, lblTxt);
            lblUsed.add(obtainUsedRect(lblTempBox.left, lblTempBox.top, lblTempBox.right, lblTempBox.bottom));
        }

        // 2. calles siguiendo el trazo en pantalla, siempre al derecho.
        // 2.50 (Andrés, Picanto): el nombre va en un punto FIJO de la vía (la mitad del tramo de esa tesela) y no en la
        // mitad de lo que se ve (antes «caminaba» por la calle al avanzar); si ahí no cabe, no se dibuja. Al girar, se
        // voltea con un margen de 15° (antes saltaba de un lado a otro cerca de la vertical). La misma calle puede
        // repetirse si los nombres quedan lejos (como en Google Maps).
        if (!lblRoads.isEmpty()) {
            java.util.Collections.sort(lblRoads, ROAD_CMP);
            lblTxt.setTypeface(android.graphics.Typeface.DEFAULT);
            lblHalo.setTypeface(android.graphics.Typeface.DEFAULT);
            lblTxt.setColor(placeColor);
            float roadTs = (lv >= 16 ? 10.5f : 9.5f) * s * pal.tk;
            lblTxt.setTextSize(roadTs);
            lblHalo.setTextSize(roadTs);
            float vo = roadTs * 0.35f;
            float rx0 = minX - 10 * s, rx1 = maxX + 10 * s, ry0 = minY - 10 * s, ry1 = maxY + 10 * s;
            float repeat = 260 * s;
            if (lblFlip.size() > 600) lblFlip.clear();
            int tries = 0;
            for (int i = 0; i < lblRoads.size() && tries < 70; i++) {
                RoadDrawRef ref = lblRoads.get(i);
                OfflineMap.RoadLabel rl = ref.rl;
                rl.anchor();
                if (rl.ak < 0) continue;
                tries++;
                int nPts = rl.pts.length / 2;
                if (lblPts.length < rl.pts.length) lblPts = new float[rl.pts.length];
                for (int q = 0; q < nPts; q++) {
                    float ux = ref.left + rl.pts[q * 2] * ts, uy = ref.top + rl.pts[q * 2 + 1] * ts;
                    if (tilted && !inQuad(ux, uy, 0)) { lblPts[q * 2] = Float.NaN; lblPts[q * 2 + 1] = Float.NaN; continue; }
                    lblP2[0] = ux; lblP2[1] = uy;
                    lblM.mapPoints(lblP2);
                    lblPts[q * 2] = lblP2[0]; lblPts[q * 2 + 1] = lblP2[1];
                }
                int k = rl.ak;
                if (!okPt(k, rx0, ry0, rx1, ry1) || !okPt(k + 1, rx0, ry0, rx1, ry1)) continue;
                // el tramo seguido (con puntos válidos y en pantalla) que contiene el punto fijo
                int a = k, b = k + 1;
                while (a > 0 && okPt(a - 1, rx0, ry0, rx1, ry1)) a--;
                while (b < nPts - 1 && okPt(b + 1, rx0, ry0, rx1, ry1)) b++;
                float runLen = 0, dA = 0;
                for (int q = a; q < b; q++) {
                    float sl = (float) Math.hypot(lblPts[q * 2 + 2] - lblPts[q * 2], lblPts[q * 2 + 3] - lblPts[q * 2 + 1]);
                    if (q == k) dA = runLen + sl * rl.af;
                    runLen += sl;
                }
                float tw = lblTxt.measureText(rl.name);
                if (dA - tw * 0.5f < 0 || dA + tw * 0.5f > runLen) continue;   // en su punto fijo no cabe: no se mueve a otro
                // ¿al derecho? por el sentido del tramo del punto fijo, con margen para no voltearse a cada rato
                float dx = lblPts[k * 2 + 2] - lblPts[k * 2], dy = lblPts[k * 2 + 3] - lblPts[k * 2 + 1];
                double ang = Math.toDegrees(Math.atan2(dy, dx));   // -180..180, 0 = hacia la derecha
                Boolean was = lblFlip.get(rl);
                boolean rev = was == null ? Math.abs(ang) > 90 : was ? Math.abs(ang) > 75 : Math.abs(ang) > 105;
                lblFlip.put(rl, rev);
                buildScreenRoadPath(a, b, rev);
                float off = (rev ? runLen - dA : dA) - tw * 0.5f;
                lblPm.setPath(lblPath, false);
                lblPm.getPosTan(off, lblPosA, null);
                lblPm.getPosTan(off + tw * 0.5f, lblPosM, null);
                lblPm.getPosTan(off + tw, lblPosB, null);
                if (!inBounds(lblPosA, minX, minY, maxX, maxY) || !inBounds(lblPosM, minX, minY, maxX, maxY)
                        || !inBounds(lblPosB, minX, minY, maxX, maxY)) continue;
                if (tooClose(rl.name, lblPosM[0], lblPosM[1], repeat)) continue;
                float bMinX = Math.min(lblPosA[0], Math.min(lblPosM[0], lblPosB[0])) - 5 * s;
                float bMaxX = Math.max(lblPosA[0], Math.max(lblPosM[0], lblPosB[0])) + 5 * s;
                float bMinY = Math.min(lblPosA[1], Math.min(lblPosM[1], lblPosB[1])) - 7 * s;
                float bMaxY = Math.max(lblPosA[1], Math.max(lblPosM[1], lblPosB[1])) + 7 * s;
                lblTempBox.set(bMinX, bMinY, bMaxX, bMaxY);
                if (intersectsUsed(lblTempBox)) continue;
                c.drawTextOnPath(rl.name, lblPath, off, vo, lblHalo);
                c.drawTextOnPath(rl.name, lblPath, off, vo, lblTxt);
                lblUsed.add(obtainUsedRect(bMinX, bMinY, bMaxX, bMaxY));
                lblNames.add(rl.name); lblNameX.add(lblPosM[0]); lblNameY.add(lblPosM[1]);
            }
        }

        // 3. POI principales y parques
        lblTxt.setTypeface(android.graphics.Typeface.DEFAULT);
        lblHalo.setTypeface(android.graphics.Typeface.DEFAULT);
        lblTxt.setColor(poiColor);
        float poiTs = 9.5f * s * pal.tk;
        lblTxt.setTextSize(poiTs);
        lblHalo.setTextSize(poiTs);
        for (int i = 0; i < lblPlaces.size() && lblUsed.size() < 26; i++) {
            PlaceDrawRef ref = lblPlaces.get(i);
            OfflineMap.PlaceLabel pl = ref.pl;
            if (!pl.isPoi) continue;
            if (!lblPlaceDone.add(pl.name)) continue;
            float tw = lblTxt.measureText(pl.name);
            lblTempBox.set(ref.sx - tw * 0.5f - 4 * s, ref.sy - poiTs - 2 * s, ref.sx + tw * 0.5f + 4 * s, ref.sy + poiTs * 0.35f + 2 * s);
            if (lblTempBox.left < minX || lblTempBox.top < minY || lblTempBox.right > maxX || lblTempBox.bottom > maxY) continue;
            if (intersectsUsed(lblTempBox)) continue;
            c.drawText(pl.name, ref.sx - tw * 0.5f, ref.sy, lblHalo);
            c.drawText(pl.name, ref.sx - tw * 0.5f, ref.sy, lblTxt);
            lblUsed.add(obtainUsedRect(lblTempBox.left, lblTempBox.top, lblTempBox.right, lblTempBox.bottom));
        }
    }

    private PlaceDrawRef obtainPlaceRef(OfflineMap.PlaceLabel pl, float sx, float sy) {
        PlaceDrawRef ref;
        if (lblPlacePoolIdx < lblPlacePool.size()) ref = lblPlacePool.get(lblPlacePoolIdx);
        else { ref = new PlaceDrawRef(); lblPlacePool.add(ref); }
        lblPlacePoolIdx++;
        ref.pl = pl; ref.sx = sx; ref.sy = sy;
        return ref;
    }

    private RoadDrawRef obtainRoadRef(OfflineMap.RoadLabel rl, float left, float top) {
        RoadDrawRef ref;
        if (lblRoadPoolIdx < lblRoadPool.size()) ref = lblRoadPool.get(lblRoadPoolIdx);
        else { ref = new RoadDrawRef(); lblRoadPool.add(ref); }
        lblRoadPoolIdx++;
        ref.rl = rl; ref.left = left; ref.top = top;
        return ref;
    }

    private RectF obtainUsedRect(float l, float t, float r, float b) {
        RectF rc;
        if (lblUsedPoolIdx < lblUsedPool.size()) rc = lblUsedPool.get(lblUsedPoolIdx);
        else { rc = new RectF(); lblUsedPool.add(rc); }
        lblUsedPoolIdx++;
        rc.set(l, t, r, b);
        return rc;
    }

    private void buildScreenRoadPath(int bestA, int bestB, boolean rev) {
        lblPath.reset();
        for (int q = 0; q <= bestB - bestA; q++) {
            int idx = rev ? bestB - q : bestA + q;
            float px = lblPts[idx * 2], py = lblPts[idx * 2 + 1];
            if (q == 0) lblPath.moveTo(px, py); else lblPath.lineTo(px, py);
        }
    }

    private final java.util.IdentityHashMap<OfflineMap.RoadLabel, Boolean> lblFlip = new java.util.IdentityHashMap<OfflineMap.RoadLabel, Boolean>();
    private final java.util.ArrayList<String> lblNames = new java.util.ArrayList<String>();
    private final java.util.ArrayList<Float> lblNameX = new java.util.ArrayList<Float>(), lblNameY = new java.util.ArrayList<Float>();

    private boolean okPt(int q, float x0, float y0, float x1, float y1) {
        float x = lblPts[q * 2], y = lblPts[q * 2 + 1];
        return x >= x0 && x <= x1 && y >= y0 && y <= y1;   // NaN (detrás del horizonte) da false
    }

    /** ¿Ya hay un nombre igual dibujado a menos de d px? (la misma calle se repite solo lejos) */
    private boolean tooClose(String name, float x, float y, float d) {
        for (int i = 0; i < lblNames.size(); i++)
            if (lblNames.get(i).equals(name) && Math.hypot(lblNameX.get(i) - x, lblNameY.get(i) - y) < d) return true;
        return false;
    }

    private boolean intersectsUsed(RectF box) {
        for (int i = 0; i < lblUsed.size(); i++) if (RectF.intersects(lblUsed.get(i), box)) return true;
        return false;
    }

    private static boolean inBounds(float[] pt, float minX, float minY, float maxX, float maxY) {
        return pt[0] >= minX && pt[0] <= maxX && pt[1] >= minY && pt[1] <= maxY;
    }

    /** Degradado arriba: del color del fondo del mapa (con la opacidad a) a transparente, en el 30 % de arriba. */
    private void drawHorizon(Canvas c, float l, float top, float r, float h, float a) {
        int col = MapStyle.background(Main.MAP_LIGHT);
        int hh = Math.round(h * 0.30f);
        if (col != horizonColor || hh != horizonH || horizon.getShader() == null) {
            horizonColor = col; horizonH = hh;
            horizon.setShader(new android.graphics.LinearGradient(0, 0, 0, hh, col, col & 0x00FFFFFF, android.graphics.Shader.TileMode.CLAMP));
        }
        horizon.setAlpha(Math.round(255 * Math.max(0, Math.min(1, a))));
        c.save();
        c.translate(0, top);
        c.drawRect(l, 0, r, hh, horizon);
        c.restore();
    }

    private float markerBase;   // giro del mapa con la flecha en el centro (la flecha apunta al rumbo menos ese giro)

    private void drawMarker(Canvas c, float x, float y, boolean rotated) {
        halo.setColor((Main.RED & 0x00FFFFFF) | 0x40000000);
        c.save();
        // 2.47.2 (#104): con la vista 3D la flecha y su halo se acuestan sobre la calle (se aplastan con la misma
        // inclinación del mapa) en vez de verse flotando; en 2D, todo igual que siempre
        float k = viewTilt && !markerInMap ? (float) Math.cos(Math.toRadians(tiltV)) : 1f;
        if (k < 0.999f) c.scale(1f, Math.max(0.5f, k), x, y);
        c.drawCircle(x, y, 22 * s, halo);
        c.rotate(Float.isNaN(dBr) ? 0 : rotated ? dBr - markerBase : dBr, x, y);
        tri.reset();
        tri.moveTo(x, y - 14 * s);
        tri.lineTo(x + 10 * s, y + 11 * s);
        tri.lineTo(x, y + 5 * s);
        tri.lineTo(x - 10 * s, y + 11 * s);
        tri.close();
        arrow.setStyle(Paint.Style.FILL);
        arrow.setColor(Main.RED);
        c.drawPath(tri, arrow);
        arrow.setStyle(Paint.Style.STROKE);
        arrow.setStrokeWidth(2 * s);
        arrow.setColor(0xFFFFFFFF);
        c.drawPath(tri, arrow);
        c.restore();
    }

    /** Alfiler con la punta en (x, y); br deshace el giro del mapa para que quede derecho. */
    private void drawPin(Canvas c, float x, float y, float br) {
        float r = 12 * s, hh = 30 * s, cy = y - hh;
        float a = (float) Math.toDegrees(Math.acos(r / hh));   // tangentes desde la punta hasta la cabeza
        c.save();
        if (br != 0) c.rotate(br, x, y);
        pinPaint.setStyle(Paint.Style.FILL);
        pinPaint.setColor(0x40000000);
        rf.set(x - 7 * s, y - 2.5f * s, x + 7 * s, y + 2.5f * s);
        c.drawOval(rf, pinPaint);
        pinPath.reset();
        pinPath.moveTo(x, y);
        rf.set(x - r, cy - r, x + r, cy + r);
        pinPath.arcTo(rf, 90 - a, -(360 - 2 * a), false);
        pinPath.close();
        pinPaint.setColor(Main.RED);
        c.drawPath(pinPath, pinPaint);
        pinPaint.setStyle(Paint.Style.STROKE);
        pinPaint.setStrokeWidth(2.5f * s);
        pinPaint.setColor(0xFFFFFFFF);
        c.drawPath(pinPath, pinPaint);
        pinPaint.setStyle(Paint.Style.FILL);
        c.drawCircle(x, cy, 4.5f * s, pinPaint);
        c.restore();
    }

    private float mapX(double lon, double fx, float cx, float ts, int n) {
        double dx = (lon + 180.0) / 360.0 * n - fx;
        if (dx > n * 0.5) dx -= n;
        else if (dx < -n * 0.5) dx += n;
        return cx + (float) (dx * ts);
    }

    private float mapY(double lat, double fy, float cy, float ts, int n) {
        double cLat = Math.max(-85.0511, Math.min(85.0511, lat));
        double lr = Math.toRadians(cLat);
        double py = (1.0 - Math.log(Math.tan(lr) + 1.0 / Math.cos(lr)) / Math.PI) / 2.0 * n;
        return cy + (float) ((py - fy) * ts);
    }

    private void drawRoute(Canvas c, double fx, double fy, float cx, float cy, float ts, int n) {
        java.util.List<Nav.Route> alts = Nav.altRoutes;
        if (alts != null && alts.size() > 1) {
            routeBack.setColor(Main.MAP_LIGHT ? 0x554A5568 : 0x779AA2B1);
            for (int ai = 0; ai < alts.size(); ai++) {
                Nav.Route ar = alts.get(ai);
                if (ar == null || ar == Nav.active || ar.pts == null || ar.pts.length < 4) continue;
                int an = ar.pts.length / 2;
                routePath.reset();
                float lx = mapX(ar.pts[1], fx, cx, ts, n), ly = mapY(ar.pts[0], fy, cy, ts, n);
                routePath.moveTo(lx, ly);
                for (int i = 1; i < an; i++) {
                    float sx = mapX(ar.pts[i * 2 + 1], fx, cx, ts, n);
                    float sy = mapY(ar.pts[i * 2], fy, cy, ts, n);
                    if (i == an - 1 || Math.abs(sx - lx) >= 2f || Math.abs(sy - ly) >= 2f) {
                        routePath.lineTo(sx, sy);
                        lx = sx;
                        ly = sy;
                    }
                }
                c.drawPath(routePath, routeBack);
            }
        }
        Nav.Route r = Nav.active;
        if (r == null || r.pts == null || r.pts.length < 4) return;
        int nPts = r.pts.length / 2;
        int start = Math.max(0, Math.min(nPts - 1, Nav.curPtIdx));
        boolean offRoute = Nav.offlineOffRoute;
        // dónde está el carro en pantalla: en «Seguir» es el centro; explorando, donde cae su posición (si no, la ruta
        // salía del centro de la vista y la raya seguía al dedo)
        float carX = cx, carY = cy;
        if ((exploring || backing) && !Double.isNaN(dLat)) { carX = mapX(dLon, fx, cx, ts, n); carY = mapY(dLat, fy, cy, ts, n); }
        float startX = offRoute ? mapX(r.pts[start * 2 + 1], fx, cx, ts, n) : carX;
        float startY = offRoute ? mapY(r.pts[start * 2], fy, cy, ts, n) : carY;
        if (offRoute) {
            routePath.reset();
            routePath.moveTo(carX, carY);
            routePath.lineTo(startX, startY);
            routeBack.setColor(Main.MAP_LIGHT ? 0xAA000000 : 0xCCFFFFFF);
            c.drawPath(routePath, routeBack);
        }
        routePath.reset();
        routePath.moveTo(startX, startY);
        float lastX = startX, lastY = startY;
        // Pantallas lentas (Picanto, Android 4.2): solo se dibuja lo que cae cerca de la vista, y se saltan puntos a menos
        // de 3 px. Antes se armaba la ruta entera en cada cuadro (~30 por segundo mientras el mapa se mueve).
        float mg = getWidth() + getHeight();
        float minX = -mg, minY = -mg, maxX = getWidth() + mg, maxY = getHeight() + mg;
        boolean penUp = false;
        for (int i = start + 1; i < nPts; i++) {
            float sx = mapX(r.pts[i * 2 + 1], fx, cx, ts, n);
            float sy = mapY(r.pts[i * 2], fy, cy, ts, n);
            boolean out = sx < minX || sx > maxX || sy < minY || sy > maxY;
            if (out) {
                // fuera de la vista: no se dibuja, pero se recuerda el punto para retomar la línea si la ruta vuelve
                lastX = sx; lastY = sy; penUp = true;
                continue;
            }
            if (penUp) { routePath.moveTo(lastX, lastY); penUp = false; }
            if (i == nPts - 1 || Math.abs(sx - lastX) >= 3f || Math.abs(sy - lastY) >= 3f) {
                routePath.lineTo(sx, sy);
                lastX = sx;
                lastY = sy;
            }
        }
        routeOut.setColor(MapStyle.routeEdge(Main.MAP_LIGHT));
        routeIn.setColor(Main.RED);
        c.drawPath(routePath, routeOut);
        c.drawPath(routePath, routeIn);

        // paradas intermedias
        if (!r.waypoints.isEmpty()) {
            destPin.setStyle(Paint.Style.FILL);
            for (int wi = 0; wi < r.waypoints.size(); wi++) {
                Nav.Place wp = r.waypoints.get(wi);
                float wx = mapX(wp.lon, fx, cx, ts, n);
                float wy = mapY(wp.lat, fy, cy, ts, n);
                destPin.setColor(0xFFFFFFFF);
                c.drawCircle(wx, wy, 7.5f * s, destPin);
                destPin.setColor(0xFFF5A623);
                c.drawCircle(wx, wy, 4.8f * s, destPin);
            }
        }

        // radares fijos en la ruta
        if (!r.cameras.isEmpty()) {
            destPin.setStyle(Paint.Style.FILL);
            for (int ci = 0; ci < r.cameras.size(); ci++) {
                Nav.Camera cam = r.cameras.get(ci);
                float kx = mapX(cam.lon, fx, cx, ts, n);
                float ky = mapY(cam.lat, fy, cy, ts, n);
                destPin.setColor(0xFFFFFFFF);
                c.drawCircle(kx, ky, 6f * s, destPin);
                destPin.setColor(0xFFE63946);
                c.drawCircle(kx, ky, 3.8f * s, destPin);
            }
        }

        // incidentes de tráfico reportados
        if (!r.incidents.isEmpty()) {
            destPin.setStyle(Paint.Style.FILL);
            for (int ii = 0; ii < r.incidents.size(); ii++) {
                Nav.Incident inc = r.incidents.get(ii);
                float ix = mapX(inc.lon, fx, cx, ts, n);
                float iy = mapY(inc.lat, fy, cy, ts, n);
                destPin.setColor(0xFF1A1D24);
                c.drawCircle(ix, iy, 7f * s, destPin);
                destPin.setColor(inc.category == 8 || inc.category == 1 ? 0xFFE63946 : 0xFFF5A623);
                c.drawCircle(ix, iy, 4.5f * s, destPin);
            }
        }

        // destino
        float dxS = mapX(r.destLon, fx, cx, ts, n);
        float dyS = mapY(r.destLat, fy, cy, ts, n);
        destPin.setStyle(Paint.Style.FILL);
        destPin.setColor(0xFFFFFFFF);
        c.drawCircle(dxS, dyS, 10 * s, destPin);
        destPin.setColor(Main.RED);
        c.drawCircle(dxS, dyS, 6.5f * s, destPin);
    }

    // ── teselas ──

    /** ask: si no está en memoria, pedirla (false = solo mirar). */
    private Bitmap get(int z, int x, int y, int layer, boolean ask) {
        return getKeyed(key(layer, layer == L_FILE ? 0 : provider, z, x, y), ask);
    }

    private Bitmap getTraffic(int z, int x, int y, int tpv, boolean ask) {
        return getKeyed(key(L_TRAFFIC, tpv, z, x, y), ask);
    }

    private Bitmap getKeyed(long k, boolean ask) {
        Bitmap b = mem.get(k);
        if (b != null || !ask) return b;
        synchronized (queue) {
            if (!pending.contains(k) && !failed.contains(k)) {
                back(k);
                pending.add(k);
                queue.addFirst(k);
                // explorando se piden muchas teselas seguidas: las más viejas (ya fuera de la vista) se descartan
                while (queue.size() > 64) pending.remove(queue.removeLast());
                if (workers < 2) { workers++; new Thread(worker).start(); }
            }
        }
        return null;
    }

    private int trafficEpochPv() {
        return (int) ((trafficGen + (System.currentTimeMillis() / TRAFFIC_TTL_MS)) & 7L);
    }

    public String trafficTpl() {
        if (sp == null || !sp.getBoolean("map_traffic", false)) return null;
        String custom = sp.getString("traffic_url", "").trim();
        if (custom.length() > 0) return custom;
        String key = sp.getString("tomtom_key", "").trim();
        if (key.length() == 0) return null;
        try {
            String ek = java.net.URLEncoder.encode(key, "UTF-8");
            return "https://api.tomtom.com/traffic/map/4/tile/flow/"
                    + (Main.MAP_LIGHT ? "relative0" : "relative0-dark")
                    + "/{z}/{x}/{y}.png?tileSize=256&key=" + ek;
        } catch (Throwable e) {
            return null;
        }
    }

    private Bitmap fetchTrafficTile(int z, int x, int y) {
        String tpl = trafficTpl();
        if (tpl == null) return null;
        int tag = tpl.hashCode() & 0xFFFF;
        File f = new File(dir, "tr_" + (Main.MAP_LIGHT ? "l" : "d") + "_" + tag + "_" + z + "_" + x + "_" + y + ".png");
        long now = System.currentTimeMillis();
        if (f.exists() && Math.abs(now - f.lastModified()) < TRAFFIC_TTL_MS) {
            Bitmap b = BitmapFactory.decodeFile(f.getAbsolutePath());
            if (b != null) return b;
        }
        if (offline()) return null;
        try {
            String url = tpl.replace("{z}", String.valueOf(z)).replace("{x}", String.valueOf(x)).replace("{y}", String.valueOf(y));
            byte[] data = Net.get(url, 6000);
            Bitmap b = BitmapFactory.decodeByteArray(data, 0, data.length);
            if (b != null) {
                FileOutputStream os = new FileOutputStream(f);
                os.write(data);
                os.close();
                return b;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private final Runnable worker = new Runnable() {
        public void run() {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
            while (true) {
                long k;
                synchronized (queue) {
                    if (queue.isEmpty()) { workers--; return; }
                    k = queue.removeFirst();
                }
                Bitmap b = null;
                int layer = (int) (k >>> 61) & 3, pv = (int) (k >>> 55) & 7, z = (int) (k >>> 48) & 31;
                int x = (int) (k >>> 24) & 0xFFFFFF, y = (int) k & 0xFFFFFF;
                try {
                    if (layer == L_FILE) {
                        OfflineMap fm = fileMap;
                        if (fm != null) {
                            if (k < 0) {   // PR #107: nombres aparte, para dibujarlos al derecho
                                OfflineMap.RenderResult rr = fm.renderWithLabels(z, x, y, fileTile, Main.MAP_LIGHT, bright, MapStyle.now());
                                labelMem.put(labelKey(z, x, y), rr.labels);
                                b = rr.bitmap;
                            } else b = fm.render(z, x, y, fileTile, Main.MAP_LIGHT, bright, MapStyle.now());
                        }
                    } else if (layer == L_TRAFFIC) {
                        b = fetchTrafficTile(z, x, y);
                    } else {
                        File f = tileFile(pv, layer, z, x, y);
                        if (f.exists()) b = BitmapFactory.decodeFile(f.getAbsolutePath());
                        // sin internet: no esperar a que falle la descarga si ya hay una tesela guardada de otra fuente
                        if (b == null && layer == 0 && offline()) {
                            Object[] any = cachedAny(z, x, y);
                            if (any != null) { b = (Bitmap) any[0]; pv = (Integer) any[1]; }
                        }
                        if (b == null) {
                            String tpl = layer == 1 ? LABELS[pv] : URLS[pv];
                            if (Main.MAP_LIGHT) tpl = tpl.replace("Dark_Gray", "Light_Gray");
                            String url = tpl.replace("{z}", String.valueOf(z)).replace("{x}", String.valueOf(x)).replace("{y}", String.valueOf(y));
                            byte[] data;
                            try {
                                data = Net.get(url, 8000);
                            } catch (Throwable ex) {
                                lastError = "[" + NAMES[pv] + "] " + ex;
                                if (layer == 0) ERR[pv] = shortErr(ex);
                                // Sin internet (no resuelve el nombre) no es culpa de la fuente: no se cambia de fuente,
                                // y si hay una tesela guardada de otra fuente se muestra esa.
                                boolean noNet = ex instanceof java.net.UnknownHostException || ex instanceof java.net.ConnectException;
                                if (layer == 0) {
                                    Object[] any = cachedAny(z, x, y);
                                    if (any != null) {
                                        netErrors++;
                                        netOffline = netErrors >= 3;
                                        final Bitmap ab = DARKEN[(Integer) any[1]] ? MapStyle.apply((Bitmap) any[0], Main.MAP_LIGHT, bright) : (Bitmap) any[0];
                                        final long fk0 = k;
                                        ui.post(new Runnable() { public void run() {
                                            synchronized (queue) { pending.remove(fk0); }
                                            mem.put(fk0, ab); arrived(fk0); invalidate();
                                        }});
                                        continue;
                                    }
                                }
                                if (!noNet && provider == pv && okCount == 0 && layer == 0) {
                                    int nx = pv;
                                    do { nx = (nx + 1) % URLS.length; if (nx == 1) rounds++; } while (URLS[nx].length() == 0);
                                    provider = nx;
                                }
                                throw ex;
                            }
                            okCount++;
                            if (layer == 0) ERR[pv] = "OK";
                            if (layer == 0 && pv > 0 && sp.getInt("map_provider", 0) != pv) sp.edit().putInt("map_provider", pv).apply();
                            b = BitmapFactory.decodeByteArray(data, 0, data.length);
                            if (b != null) {
                                FileOutputStream os = new FileOutputStream(f);
                                os.write(data);
                                os.close();
                                netErrors = 0;
                                netOffline = false;
                            }
                        }
                        if (b != null && DARKEN[pv] && layer == 0) b = MapStyle.apply(b, Main.MAP_LIGHT, bright);   // 2.50: estilo del mapa (#100)
                    }
                } catch (Throwable e) {
                    if (layer != L_FILE && layer != L_TRAFFIC) { netErrors++; netOffline = netErrors >= 3; }
                    else if (layer == L_FILE) lastError = "[archivo] " + e;
                }
                final long fk = k;
                final Bitmap fb = b;
                ui.post(new Runnable() {
                    public void run() {
                        synchronized (queue) { pending.remove(fk); }
                        if (fb != null) { mem.put(fk, fb); arrived(fk); invalidate(); }
                        else retryLater(fk);
                    }
                });
            }
        }
    };

    private void retryLater(final long k) {
        synchronized (queue) { failed.add(k); }
        ui.postDelayed(new Runnable() {
            public void run() { synchronized (queue) { failed.remove(k); } invalidate(); }
        }, rounds >= 2 ? 60000 : 15000);
        trimDisk();
    }

    private long lastTrim;

    /** Limita la caché en disco a ~60 MB. */
    private void trimDisk() {
        long now = System.currentTimeMillis();
        if (now - lastTrim < 600000) return;
        lastTrim = now;
        new Thread(new Runnable() {
            public void run() {
                File[] fs = dir.listFiles();
                if (fs == null) return;
                long total = 0;
                for (File f : fs) total += f.length();
                if (total < 60L * 1024 * 1024) return;
                java.util.Arrays.sort(fs, new java.util.Comparator<File>() {
                    public int compare(File a, File b) { long d = a.lastModified() - b.lastModified(); return d > 0 ? 1 : d < 0 ? -1 : 0; }
                });
                for (File f : fs) { if (total < 45L * 1024 * 1024) break; total -= f.length(); f.delete(); }
            }
        }).start();
    }
}
