package com.epod.utilities;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.net.wifi.WifiConfiguration;
import android.net.wifi.WifiManager;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Foreground service hosting FileTransferServer and optional LocalOnlyHotspot.
 */
public class FileTransferService extends Service {
    private static final String TAG = "FileTransferSvc";
    private static final String CHANNEL_ID = "file_transfer_channel";
    private static final int NOTIF_ID = 1002;
    private static final int NOTIF_CONTENT_REQ = 3001;
    private static final int NOTIF_STOP_REQ = 3002;

    private static final int PORT_START = 8080;
    private static final int PORT_END = 8089;
    private static final long IDLE_CHECK_INTERVAL_MS = 15_000L;
    private static final int HOTSPOT_IP_POLL_ATTEMPTS = 15;
    private static final long HOTSPOT_IP_POLL_INTERVAL_MS = 200L;

    public static final String ACTION_START_WIFI = "com.epod.utilities.action.FT_START_WIFI";
    public static final String ACTION_START_HOTSPOT = "com.epod.utilities.action.FT_START_HOTSPOT";
    public static final String ACTION_STOP = "com.epod.utilities.action.FT_STOP";

    public static final int MODE_STOPPED = 0;
    public static final int MODE_WIFI = 1;
    public static final int MODE_HOTSPOT = 2;

    public interface Listener {
        void onFileTransferStateChanged();
    }

    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

    private static volatile boolean sRunning = false;
    private static volatile boolean sStarting = false;
    private static volatile int sMode = MODE_STOPPED;
    private static volatile String sPrimaryUrl = "";
    private static volatile List<String> sSecondaryUrls = Collections.emptyList();
    private static volatile String sActivePin = null;
    private static volatile String sHotspotSsid = "";
    private static volatile String sHotspotPassword = "";
    private static volatile String sLastError = null;
    private static volatile int sPort = -1;

    private final SecureRandom secureRandom = new SecureRandom();
    private final AtomicInteger sessionSeq = new AtomicInteger(0);
    private final MediaThumbnailProvider thumbnailProvider = new MediaThumbnailProvider();

    private FileTransferServer server;
    private WifiManager.LocalOnlyHotspotReservation hotspotReservation;
    private WifiManager.WifiLock wifiLock;
    private volatile long lastActivityElapsedMs;
    private volatile boolean destroyed = false;

    private final Runnable idleCheckRunnable = new Runnable() {
        @Override
        public void run() {
            if (destroyed || !sRunning) {
                return;
            }
            if (server != null && server.getActiveRequestCount() > 0) {
                lastActivityElapsedMs = SystemClock.elapsedRealtime();
                MAIN_HANDLER.postDelayed(this, IDLE_CHECK_INTERVAL_MS);
                return;
            }
            int timeoutMin = Prefs.getIdleTimeoutMin(FileTransferService.this);
            if (timeoutMin > 0) {
                long elapsed = SystemClock.elapsedRealtime() - lastActivityElapsedMs;
                if (elapsed >= timeoutMin * 60_000L) {
                    Log.i(TAG, "Idle timeout reached (" + timeoutMin + "m); stopping server");
                    teardownSession(null);
                    stopSelf();
                    return;
                }
            }
            MAIN_HANDLER.postDelayed(this, IDLE_CHECK_INTERVAL_MS);
        }
    };

    private final FileTransferServer.Callback serverCallback = new FileTransferServer.Callback() {
        @Override
        public void onActivity() {
            lastActivityElapsedMs = SystemClock.elapsedRealtime();
        }

        @Override
        public void onTextDropReceived(final String text) {
            final Context app = getApplicationContext();
            Prefs.setLastTextDrop(app, text);
            MAIN_HANDLER.post(() -> {
                ClipboardManager cm = (ClipboardManager) app.getSystemService(Context.CLIPBOARD_SERVICE);
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("File Transfer", text != null ? text : ""));
                }
                notifyListeners();
            });
        }

        @Override
        public String getSharedText() {
            return Prefs.getLastTextDrop(getApplicationContext());
        }
    };

    // ==================== Static Control & State API ====================

    public static void startWifi(Context context) {
        Context app = context.getApplicationContext();
        sLastError = null;
        Intent i = new Intent(app, FileTransferService.class).setAction(ACTION_START_WIFI);
        app.startForegroundService(i);
    }

    public static void startHotspot(Context context) {
        Context app = context.getApplicationContext();
        sLastError = null;
        Intent i = new Intent(app, FileTransferService.class).setAction(ACTION_START_HOTSPOT);
        app.startForegroundService(i);
    }

    public static void stop(Context context) {
        Context app = context.getApplicationContext();
        if (sRunning || sStarting) {
            Intent i = new Intent(app, FileTransferService.class).setAction(ACTION_STOP);
            app.startService(i);
        } else {
            app.stopService(new Intent(app, FileTransferService.class));
        }
    }

    public static void updateSharedText(Context context, String text) {
        Context app = context.getApplicationContext();
        Prefs.setLastTextDrop(app, text);
        MAIN_HANDLER.post(FileTransferService::notifyListeners);
    }

    public static void clearLastError() {
        sLastError = null;
        notifyListeners();
    }

    public static boolean isRunning() {
        return sRunning;
    }

    public static boolean isStarting() {
        return sStarting;
    }

    public static int getMode() {
        return sMode;
    }

    public static String getPrimaryUrl() {
        return sPrimaryUrl;
    }

    public static List<String> getSecondaryUrls() {
        return sSecondaryUrls;
    }

    public static String getActivePin() {
        return sActivePin;
    }

    public static String getHotspotSsid() {
        return sHotspotSsid;
    }

    public static String getHotspotPassword() {
        return sHotspotPassword;
    }

    public static String getLastError() {
        return sLastError;
    }

    public static int getPort() {
        return sPort;
    }

    public static void addListener(Listener listener) {
        if (listener != null) {
            LISTENERS.addIfAbsent(listener);
        }
    }

    public static void removeListener(Listener listener) {
        if (listener != null) {
            LISTENERS.remove(listener);
        }
    }

    private static void notifyListeners() {
        for (Listener l : LISTENERS) {
            try {
                l.onFileTransferStateChanged();
            } catch (RuntimeException ignored) {
            }
        }
    }

    // ==================== Service Lifecycle ====================

    @Override
    public void onCreate() {
        super.onCreate();
        destroyed = false;
        ensureNotificationChannel();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            teardownSession(null);
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_START_WIFI.equals(action)) {
            startForeground(NOTIF_ID, buildNotification("Starting Wi-Fi transfer..."));
            beginWifiStart();
            return START_NOT_STICKY;
        }

        if (ACTION_START_HOTSPOT.equals(action)) {
            startForeground(NOTIF_ID, buildNotification("Starting Direct Hotspot..."));
            beginHotspotStart();
            return START_NOT_STICKY;
        }

        // Unexpected null/unknown intent: ensure foreground contract then stop cleanly
        startForeground(NOTIF_ID, buildNotification("File Transfer"));
        teardownSession(null);
        stopSelf();
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        teardownSession(sLastError);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ==================== Start / Stop Flows ====================

    private void beginWifiStart() {
        teardownSession(null);
        final int seq = sessionSeq.incrementAndGet();
        sStarting = true;
        sRunning = false;
        sMode = MODE_WIFI;
        sLastError = null;
        notifyListeners();

        final String pin = resolvePin(Prefs.getWifiPinMode(this));
        final File rootDir = Environment.getExternalStorageDirectory();

        Thread worker = new Thread(() -> {
            if (rootDir == null || !rootDir.exists() || !rootDir.isDirectory()) {
                failStartOnMain(seq, "Storage directory is unavailable.");
                return;
            }
            List<NetAddr> addrs = enumerateLocalIpv4(MODE_WIFI, Collections.emptySet());
            if (addrs.isEmpty()) {
                failStartOnMain(seq, "No active Wi-Fi connection. Connect to Wi-Fi and try again.");
                return;
            }
            FileTransferServer started;
            try {
                started = FileTransferServer.startOnAvailablePort(
                        rootDir, PORT_START, PORT_END, pin, serverCallback);
                started.setThumbnailProvider(thumbnailProvider);
            } catch (IOException e) {
                failStartOnMain(seq, "Could not start server: " + e.getMessage());
                return;
            }

            final int boundPort = started.getPort();
            final List<String> urls = buildUrls(addrs, boundPort);
            MAIN_HANDLER.post(() -> {
                if (destroyed || seq != sessionSeq.get()) {
                    started.stop();
                    return;
                }
                finishStartOnMain(started, MODE_WIFI, boundPort, pin, urls, "", "");
            });
        }, "epod-ft-wifi-start");
        worker.setDaemon(true);
        worker.start();
    }

    private void beginHotspotStart() {
        teardownSession(null);
        final int seq = sessionSeq.incrementAndGet();
        sStarting = true;
        sRunning = false;
        sMode = MODE_HOTSPOT;
        sLastError = null;
        notifyListeners();

        final WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null) {
            failStartOnMain(seq, "Wi-Fi service is unavailable.");
            return;
        }

        final Set<String> preHotspotIps = new HashSet<>();
        for (NetAddr na : enumerateLocalIpv4(MODE_WIFI, Collections.emptySet())) {
            preHotspotIps.add(na.ip);
        }

        final String pin = resolvePin(Prefs.getHotspotPinMode(this));
        final File rootDir = Environment.getExternalStorageDirectory();

        try {
            wm.startLocalOnlyHotspot(new WifiManager.LocalOnlyHotspotCallback() {
                @Override
                public void onStarted(WifiManager.LocalOnlyHotspotReservation reservation) {
                    if (destroyed || seq != sessionSeq.get()) {
                        reservation.close();
                        return;
                    }
                    hotspotReservation = reservation;
                    String[] creds = extractHotspotCredentials(reservation);
                    final String ssid = creds[0];
                    final String password = creds[1];
                    updateNotification("Hotspot starting (" + ssid + ")...");

                    Thread worker = new Thread(() -> {
                        if (rootDir == null || !rootDir.exists() || !rootDir.isDirectory()) {
                            failStartOnMain(seq, "Storage directory is unavailable.");
                            return;
                        }
                        List<NetAddr> addrs = pollHotspotIpv4(seq, preHotspotIps);
                        if (destroyed || seq != sessionSeq.get()) {
                            return;
                        }
                        if (addrs.isEmpty()) {
                            failStartOnMain(seq, "Hotspot started, but no local IP address was assigned.");
                            return;
                        }
                        FileTransferServer started;
                        try {
                            started = FileTransferServer.startOnAvailablePort(
                                    rootDir, PORT_START, PORT_END, pin, serverCallback);
                            started.setThumbnailProvider(thumbnailProvider);
                        } catch (IOException e) {
                            failStartOnMain(seq, "Could not start server: " + e.getMessage());
                            return;
                        }
                        final int boundPort = started.getPort();
                        final List<String> urls = buildUrls(addrs, boundPort);
                        MAIN_HANDLER.post(() -> {
                            if (destroyed || seq != sessionSeq.get()) {
                                started.stop();
                                return;
                            }
                            finishStartOnMain(started, MODE_HOTSPOT, boundPort, pin, urls, ssid, password);
                        });
                    }, "epod-ft-hotspot-start");
                    worker.setDaemon(true);
                    worker.start();
                }

                @Override
                public void onStopped() {
                    MAIN_HANDLER.post(() -> {
                        if (destroyed || seq != sessionSeq.get()) {
                            return;
                        }
                        if (sRunning || sStarting) {
                            teardownSession("Hotspot was stopped by the system.");
                            stopSelf();
                        }
                    });
                }

                @Override
                public void onFailed(int reason) {
                    failStartOnMain(seq, formatHotspotError(reason));
                }
            }, MAIN_HANDLER);
        } catch (SecurityException e) {
            failStartOnMain(seq, "Location permission & Location Services are required for Direct Hotspot.");
        } catch (IllegalStateException e) {
            failStartOnMain(seq, "Cannot start Direct Hotspot: " + e.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private static String[] extractHotspotCredentials(WifiManager.LocalOnlyHotspotReservation reservation) {
        WifiConfiguration cfg = reservation.getWifiConfiguration();
        String ssid = (cfg != null && cfg.SSID != null) ? cfg.SSID : "";
        String pass = (cfg != null && cfg.preSharedKey != null) ? cfg.preSharedKey : "";
        return new String[]{ssid, pass};
    }

    private List<NetAddr> pollHotspotIpv4(int seq, Set<String> preHotspotIps) {
        List<NetAddr> fallback = Collections.emptyList();
        for (int attempt = 0; attempt < HOTSPOT_IP_POLL_ATTEMPTS; attempt++) {
            if (destroyed || seq != sessionSeq.get()) {
                return Collections.emptyList();
            }
            List<NetAddr> all = enumerateLocalIpv4(MODE_HOTSPOT, preHotspotIps);
            for (NetAddr na : all) {
                if (na.priority <= 1) {
                    return all;
                }
            }
            if (!all.isEmpty()) {
                fallback = all;
            }
            try {
                Thread.sleep(HOTSPOT_IP_POLL_INTERVAL_MS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        return fallback;
    }

    private void finishStartOnMain(
            FileTransferServer startedServer,
            int mode,
            int port,
            String pin,
            List<String> urls,
            String ssid,
            String password) {
        this.server = startedServer;
        acquireWifiLock();
        lastActivityElapsedMs = SystemClock.elapsedRealtime();

        sRunning = true;
        sStarting = false;
        sMode = mode;
        sPort = port;
        sActivePin = pin;
        sHotspotSsid = ssid != null ? ssid : "";
        sHotspotPassword = password != null ? password : "";
        sPrimaryUrl = urls.isEmpty() ? "" : urls.get(0);
        sSecondaryUrls = urls.size() > 1
                ? Collections.unmodifiableList(new ArrayList<>(urls.subList(1, urls.size())))
                : Collections.emptyList();
        sLastError = null;

        String modeLabel = (mode == MODE_HOTSPOT) ? "Hotspot" : "Wi-Fi";
        updateNotification(modeLabel + ": " + sPrimaryUrl);
        MAIN_HANDLER.removeCallbacks(idleCheckRunnable);
        MAIN_HANDLER.postDelayed(idleCheckRunnable, IDLE_CHECK_INTERVAL_MS);
        notifyListeners();
        Log.i(TAG, "File Transfer started (" + modeLabel + ") at " + sPrimaryUrl);
    }

    private void failStartOnMain(int seq, String message) {
        MAIN_HANDLER.post(() -> {
            if (seq != sessionSeq.get()) {
                return;
            }
            teardownSession(message);
            stopSelf();
        });
    }

    private void teardownSession(String errorOrNull) {
        sessionSeq.incrementAndGet();
        MAIN_HANDLER.removeCallbacks(idleCheckRunnable);

        if (server != null) {
            try {
                server.stop();
            } catch (RuntimeException ignored) {
            }
            server = null;
        }
        thumbnailProvider.clearCache();
        if (hotspotReservation != null) {
            try {
                hotspotReservation.close();
            } catch (RuntimeException ignored) {
            }
            hotspotReservation = null;
        }
        releaseWifiLock();

        sRunning = false;
        sStarting = false;
        sMode = MODE_STOPPED;
        sPrimaryUrl = "";
        sSecondaryUrls = Collections.emptyList();
        sActivePin = null;
        sHotspotSsid = "";
        sHotspotPassword = "";
        sPort = -1;
        sLastError = errorOrNull;

        notifyListeners();
    }

    private String resolvePin(String mode) {
        if (Prefs.PIN_OFF.equals(mode)) {
            return null;
        }
        if (Prefs.PIN_CUSTOM.equals(mode)) {
            String custom = Prefs.getCustomPin(this);
            if (custom.length() == 4) {
                return custom;
            }
        }
        return String.format(Locale.US, "%04d", secureRandom.nextInt(10_000));
    }

    private void acquireWifiLock() {
        releaseWifiLock();
        WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        if (wm == null) {
            return;
        }
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "epod:FileTransfer");
        wifiLock.setReferenceCounted(false);
        wifiLock.acquire();
    }

    private void releaseWifiLock() {
        if (wifiLock != null) {
            try {
                if (wifiLock.isHeld()) {
                    wifiLock.release();
                }
            } catch (RuntimeException ignored) {
            }
            wifiLock = null;
        }
    }

    private static String formatHotspotError(int reason) {
        switch (reason) {
            case WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE:
                return "Hotspot unavailable: turn off system hotspot or incompatible Wi-Fi mode.";
            case WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED:
                return "Direct Hotspot is disallowed by system policy.";
            case WifiManager.LocalOnlyHotspotCallback.ERROR_GENERIC:
                return "Direct Hotspot failed to start (generic error).";
            default:
                return "Direct Hotspot failed to start (error " + reason + ").";
        }
    }

    // ==================== Network IP Enumeration ====================

    private static final class NetAddr {
        final String ifName;
        final String ip;
        final int priority;

        NetAddr(String ifName, String ip, int priority) {
            this.ifName = ifName;
            this.ip = ip;
            this.priority = priority;
        }
    }

    private static List<NetAddr> enumerateLocalIpv4(int mode, Set<String> preHotspotIps) {
        List<NetAddr> out = new ArrayList<>();
        Enumeration<NetworkInterface> nifs;
        try {
            nifs = NetworkInterface.getNetworkInterfaces();
        } catch (SocketException e) {
            return out;
        }
        if (nifs == null) {
            return out;
        }
        while (nifs.hasMoreElements()) {
            NetworkInterface nif = nifs.nextElement();
            if (nif == null) {
                continue;
            }
            String name = nif.getName();
            if (name == null) {
                continue;
            }
            String lower = name.toLowerCase(Locale.US);
            try {
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
            } catch (SocketException e) {
                continue;
            }
            if (isExcludedInterface(lower)) {
                continue;
            }
            Enumeration<InetAddress> addrs = nif.getInetAddresses();
            while (addrs.hasMoreElements()) {
                InetAddress addr = addrs.nextElement();
                if (!(addr instanceof Inet4Address)) {
                    continue;
                }
                if (addr.isLoopbackAddress() || addr.isLinkLocalAddress()) {
                    continue;
                }
                String host = addr.getHostAddress();
                if (host == null || host.isEmpty()) {
                    continue;
                }
                int prio = rankInterface(lower, host, mode, preHotspotIps);
                out.add(new NetAddr(lower, host, prio));
            }
        }
        Collections.sort(out, new Comparator<NetAddr>() {
            @Override
            public int compare(NetAddr a, NetAddr b) {
                int p = Integer.compare(a.priority, b.priority);
                if (p != 0) {
                    return p;
                }
                return a.ifName.compareTo(b.ifName);
            }
        });
        return out;
    }

    private static boolean isExcludedInterface(String lowerName) {
        return lowerName.startsWith("lo")
                || lowerName.startsWith("rmnet")
                || lowerName.startsWith("ccmni")
                || lowerName.startsWith("pdp")
                || lowerName.startsWith("clat")
                || lowerName.startsWith("v4-rmnet")
                || lowerName.startsWith("dummy");
    }

    private static int rankInterface(String lowerName, String ip, int mode, Set<String> preHotspotIps) {
        if (mode == MODE_HOTSPOT) {
            if (lowerName.startsWith("ap") || lowerName.startsWith("swlan")) {
                return 0;
            }
            if (lowerName.startsWith("wlan") && (!preHotspotIps.contains(ip)
                    || ip.startsWith("192.168.43.") || ip.startsWith("192.168.49."))) {
                return 1;
            }
            if (lowerName.startsWith("wlan")) {
                return 2;
            }
            if (lowerName.startsWith("eth") || lowerName.startsWith("rndis") || lowerName.startsWith("usb")) {
                return 3;
            }
            return 4;
        }
        if (lowerName.startsWith("wlan")) {
            return 0;
        }
        if (lowerName.startsWith("ap") || lowerName.startsWith("swlan")) {
            return 1;
        }
        if (lowerName.startsWith("eth") || lowerName.startsWith("rndis") || lowerName.startsWith("usb")) {
            return 2;
        }
        return 3;
    }

    private static List<String> buildUrls(List<NetAddr> addrs, int port) {
        List<String> urls = new ArrayList<>(addrs.size());
        for (NetAddr na : addrs) {
            String url = "http://" + na.ip + ":" + port;
            if (!urls.contains(url)) {
                urls.add(url);
            }
        }
        return urls;
    }

    // ==================== Notifications ====================

    private void ensureNotificationChannel() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "File Transfer",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
    }

    private void updateNotification(String contentText) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            nm.notify(NOTIF_ID, buildNotification(contentText));
        }
    }

    private Notification buildNotification(String contentText) {
        Intent openIntent = new Intent(this, FileTransferActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent contentPi = PendingIntent.getActivity(
                this,
                NOTIF_CONTENT_REQ,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Intent stopIntent = new Intent(this, FileTransferService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this,
                NOTIF_STOP_REQ,
                stopIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Notification.Action stopAction = new Notification.Action.Builder(
                null, "Stop", stopPi).build();

        return new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("File Transfer Active")
                .setContentText(contentText)
                .setContentIntent(contentPi)
                .addAction(stopAction)
                .setOngoing(true)
                .build();
    }
}
