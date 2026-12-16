package com.epod.utilities;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.Uri;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Controller and shared ref-counted NSD/connectivity monitor for Tailscale and Wireless Debugging toggles.
 */
final class QuickToggleController {
    private static final String TAG = "QuickToggleCtrl";
    private static final String TAILSCALE_PKG = "com.tailscale.ipn";
    private static final String TAILSCALE_RECEIVER = "com.tailscale.ipn.IPNReceiver";
    private static final String ACTION_TAILSCALE_CONNECT = "com.tailscale.ipn.CONNECT_VPN";
    private static final String ACTION_TAILSCALE_DISCONNECT = "com.tailscale.ipn.DISCONNECT_VPN";
    private static final String SETTING_ADB_WIFI_ENABLED = "adb_wifi_enabled";
    private static final String ADB_TLS_SERVICE_TYPE = "_adb-tls-connect._tcp.";

    private QuickToggleController() {}

    static boolean isTailscaleInstalled(Context context) {
        if (context == null) return false;
        try {
            context.getPackageManager().getPackageInfo(TAILSCALE_PKG, 0);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    static boolean isTailscaleVpnActive(Context context) {
        if (context == null) return false;
        ConnectivityManager cm = (ConnectivityManager) context.getApplicationContext()
                .getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        Network[] networks = cm.getAllNetworks();
        if (networks == null) return false;
        for (Network net : networks) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                return true;
            }
        }
        return false;
    }

    static boolean setTailscaleConnected(Context context, boolean connect) {
        if (!isTailscaleInstalled(context)) {
            return false;
        }
        Intent intent = new Intent(connect ? ACTION_TAILSCALE_CONNECT : ACTION_TAILSCALE_DISCONNECT);
        intent.setComponent(new ComponentName(TAILSCALE_PKG, TAILSCALE_RECEIVER));
        try {
            context.sendBroadcast(intent);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Failed to send Tailscale broadcast", e);
            return false;
        }
    }

    static boolean hasWriteSecureSettings(Context context) {
        if (context == null) return false;
        return context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                == PackageManager.PERMISSION_GRANTED;
    }

    static boolean isWirelessAdbEnabled(Context context) {
        if (context == null) return false;
        return Settings.Global.getInt(context.getContentResolver(), SETTING_ADB_WIFI_ENABLED, 0) == 1;
    }

    static boolean setWirelessAdbEnabled(Context context, boolean enabled) {
        if (!hasWriteSecureSettings(context)) {
            return false;
        }
        try {
            return Settings.Global.putInt(
                    context.getContentResolver(),
                    SETTING_ADB_WIFI_ENABLED,
                    enabled ? 1 : 0);
        } catch (SecurityException e) {
            Log.w(TAG, "WRITE_SECURE_SETTINGS denied when toggling Wireless ADB", e);
            return false;
        }
    }

    static boolean isWifiConnected(Context context) {
        if (context == null) return false;
        ConnectivityManager cm = (ConnectivityManager) context.getApplicationContext()
                .getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        Network[] networks = cm.getAllNetworks();
        if (networks == null) return false;
        for (Network net : networks) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return true;
            }
        }
        return false;
    }

    static boolean copyToClipboard(Context context, String label, String text) {
        if (context == null || text == null || text.isEmpty()) {
            return false;
        }
        ClipboardManager cm = (ClipboardManager) context.getApplicationContext()
                .getSystemService(Context.CLIPBOARD_SERVICE);
        if (cm == null) return false;
        try {
            cm.setPrimaryClip(ClipData.newPlainText(label != null ? label : "Text", text));
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "Clipboard copy failed", e);
            return false;
        }
    }

    static List<WirelessAdbPolicy.InterfaceAddressInfo> collectInterfaceInfos() {
        List<WirelessAdbPolicy.InterfaceAddressInfo> out = new ArrayList<>();
        Enumeration<NetworkInterface> nifs;
        try {
            nifs = NetworkInterface.getNetworkInterfaces();
        } catch (SocketException e) {
            return out;
        }
        if (nifs == null) return out;
        while (nifs.hasMoreElements()) {
            NetworkInterface nif = nifs.nextElement();
            if (nif == null) continue;
            String name = nif.getName();
            boolean up;
            boolean nifLoopback;
            try {
                up = nif.isUp();
                nifLoopback = nif.isLoopback();
            } catch (SocketException e) {
                continue;
            }
            Enumeration<InetAddress> addrs = nif.getInetAddresses();
            while (addrs.hasMoreElements()) {
                InetAddress addr = addrs.nextElement();
                if (addr == null) continue;
                out.add(new WirelessAdbPolicy.InterfaceAddressInfo(
                        name,
                        addr.getAddress(),
                        addr.getHostAddress(),
                        nifLoopback || addr.isLoopbackAddress(),
                        addr.isLinkLocalAddress(),
                        up));
            }
        }
        return out;
    }

    static List<byte[]> collectLocalHostAddresses() {
        List<byte[]> out = new ArrayList<>();
        for (WirelessAdbPolicy.InterfaceAddressInfo info : collectInterfaceInfos()) {
            if (info.up && !info.loopback && info.addrBytes != null) {
                out.add(info.addrBytes);
            }
        }
        return out;
    }

    static void onBeamConfigChanged() {
        SharedMonitorCore core = WirelessAdbEndpointMonitor.getCoreOrNull();
        if (core != null) {
            core.onBeamConfigChanged();
        }
    }

    static boolean isLocalTcpPortOpen(int port) {
        if (port < 1 || port > 65535) {
            return false;
        }
        try (Socket socket = new Socket()) {
            InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
            socket.connect(new InetSocketAddress(loopback, port), 150);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    static final class WirelessAdbEndpointMonitor {
        enum BeamStatus {
            IDLE,
            BEAMING,
            BEAMED,
            FAILED
        }

        static final class State {
            final boolean tailscaleInstalled;
            final boolean tailscaleActive;
            final boolean adbEnabled;
            final boolean hasSecurePerm;
            final boolean wifiConnected;
            final String displayIp;
            final int port;
            final boolean beamConfigured;
            final boolean autoBeamEnabled;
            final BeamStatus beamStatus;
            final String beamMessage;
            final String lastBeamedEndpoint;

            State(
                    boolean tailscaleInstalled,
                    boolean tailscaleActive,
                    boolean adbEnabled,
                    boolean hasSecurePerm,
                    boolean wifiConnected,
                    String displayIp,
                    int port,
                    boolean beamConfigured,
                    boolean autoBeamEnabled,
                    BeamStatus beamStatus,
                    String beamMessage,
                    String lastBeamedEndpoint) {
                this.tailscaleInstalled = tailscaleInstalled;
                this.tailscaleActive = tailscaleActive;
                this.adbEnabled = adbEnabled;
                this.hasSecurePerm = hasSecurePerm;
                this.wifiConnected = wifiConnected;
                this.displayIp = displayIp;
                this.port = port;
                this.beamConfigured = beamConfigured;
                this.autoBeamEnabled = autoBeamEnabled;
                this.beamStatus = beamStatus != null ? beamStatus : BeamStatus.IDLE;
                this.beamMessage = beamMessage != null ? beamMessage : "";
                this.lastBeamedEndpoint = lastBeamedEndpoint;
            }
        }

        interface Listener {
            void onStateChanged(State state);
        }

        private static SharedMonitorCore sCore;

        private final Context appContext;
        private final Listener listener;
        private boolean started = false;

        WirelessAdbEndpointMonitor(Context context, Listener listener) {
            this.appContext = context.getApplicationContext();
            this.listener = listener;
        }

        private static synchronized SharedMonitorCore getCore(Context appContext) {
            if (sCore == null) {
                sCore = new SharedMonitorCore(appContext);
            }
            return sCore;
        }

        private static synchronized SharedMonitorCore getCoreOrNull() {
            return sCore;
        }

        void start() {
            if (started) {
                return;
            }
            started = true;
            getCore(appContext).addMonitor(this);
        }

        void stop() {
            if (!started) {
                return;
            }
            started = false;
            getCore(appContext).removeMonitor(this);
        }

        void refreshNow() {
            if (!started) {
                return;
            }
            getCore(appContext).refreshNow();
        }

        void schedulePostToggleRefreshes() {
            if (!started) {
                return;
            }
            getCore(appContext).schedulePostToggleRefreshes();
        }

        void triggerManualBeam() {
            if (!started) {
                return;
            }
            getCore(appContext).triggerManualBeam();
        }

        private void deliverState(State state) {
            if (started && listener != null) {
                listener.onStateChanged(state);
            }
        }
    }

    /**
     * Ref-counted process-wide NSD & connectivity monitor so overlapping surfaces (Activity + A11y sheet)
     * never run concurrent NsdManager discovery/resolve calls against Android 12's single-slot resolver.
     */
    private static final class SharedMonitorCore {
        private static final int MAX_RESOLVE_RETRIES = 3;
        private static final long RESOLVE_RETRY_DELAY_MS = 250L;

        private static final class PendingResolve {
            final NsdServiceInfo info;
            final int attempt;

            PendingResolve(NsdServiceInfo info, int attempt) {
                this.info = info;
                this.attempt = attempt;
            }
        }

        private final Context appContext;
        private final Handler mainHandler = new Handler(Looper.getMainLooper());
        private final Set<WirelessAdbEndpointMonitor> activeMonitors = new LinkedHashSet<>();
        private final ArrayDeque<PendingResolve> resolveQueue = new ArrayDeque<>();

        private boolean coreActive = false;
        private boolean discoveryActive = false;
        private int activeDiscoveryGen = 0;

        // Monotonic resolve token guarding single-slot NsdManager.resolveService;
        // non-zero means a platform resolve call is still in flight.
        private long resolveTokenSeq = 0L;
        private long inFlightResolveToken = 0L;
        private boolean retryPending = false;

        private NsdManager nsdManager;
        private NsdManager.DiscoveryListener discoveryListener;
        private ConnectivityManager connectivityManager;
        private ConnectivityManager.NetworkCallback networkCallback;
        private ContentObserver adbSettingObserver;

        private String activeServiceName = null;
        private String resolvedHostIp = null;
        private int discoveredPort = 0;

        private ExecutorService beamExecutor;
        private ExecutorService probeExecutor;
        private volatile long beamRequestSeq = 0L;
        private volatile long probeSessionGen = 0L;
        private int lastProbedCachedPort = 0;
        private String lastAutoBeamAttemptedEndpoint = null;
        private WirelessAdbEndpointMonitor.BeamStatus beamStatus = WirelessAdbEndpointMonitor.BeamStatus.IDLE;
        private String beamMessage = "";
        private String lastBeamedEndpoint = null;
        private String beamOutcomeEndpoint = null;

        private final Runnable refreshRunnable = this::refreshNow;
        private final Runnable retryResolveRunnable = () -> {
            retryPending = false;
            if (coreActive && discoveryActive) {
                drainResolveQueue();
            }
        };

        SharedMonitorCore(Context appContext) {
            this.appContext = appContext.getApplicationContext();
        }

        private ExecutorService getBeamExecutor() {
            if (beamExecutor == null) {
                beamExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "adb-beam-sender");
                    t.setDaemon(true);
                    return t;
                });
            }
            return beamExecutor;
        }

        private ExecutorService getProbeExecutor() {
            if (probeExecutor == null) {
                probeExecutor = Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "adb-port-probe");
                    t.setDaemon(true);
                    return t;
                });
            }
            return probeExecutor;
        }

        void addMonitor(WirelessAdbEndpointMonitor monitor) {
            runOnMain(() -> {
                if (!monitor.started) {
                    return;
                }
                boolean first = activeMonitors.isEmpty();
                activeMonitors.add(monitor);
                if (first) {
                    coreActive = true;
                    registerNetworkCallback();
                    registerAdbObserver();
                }
                syncDiscoveryState();
                WirelessAdbEndpointMonitor.State state = buildState();
                if (maybeStartAutoBeam(state)) {
                    emitStateToAll();
                } else {
                    monitor.deliverState(state);
                }
            });
        }

        void removeMonitor(WirelessAdbEndpointMonitor monitor) {
            runOnMain(() -> {
                activeMonitors.remove(monitor);
                if (activeMonitors.isEmpty() && coreActive) {
                    coreActive = false;
                    mainHandler.removeCallbacks(refreshRunnable);
                    mainHandler.removeCallbacks(retryResolveRunnable);
                    retryPending = false;
                    stopDiscovery();
                    unregisterNetworkCallback();
                    unregisterAdbObserver();
                    activeServiceName = null;
                    resolvedHostIp = null;
                    discoveredPort = 0;
                    probeSessionGen++;
                    lastProbedCachedPort = 0;
                    if (beamStatus == WirelessAdbEndpointMonitor.BeamStatus.BEAMING) {
                        beamRequestSeq++;
                        beamStatus = WirelessAdbEndpointMonitor.BeamStatus.IDLE;
                        beamMessage = "";
                        beamOutcomeEndpoint = null;
                    }
                }
            });
        }

        void refreshNow() {
            runOnMain(() -> {
                if (!coreActive) {
                    return;
                }
                syncDiscoveryState();
                evaluateAutoBeamAndEmit();
            });
        }

        void schedulePostToggleRefreshes() {
            runOnMain(() -> {
                if (!coreActive) {
                    return;
                }
                mainHandler.removeCallbacks(refreshRunnable);
                syncDiscoveryState();
                evaluateAutoBeamAndEmit();
                mainHandler.postDelayed(refreshRunnable, 400L);
                mainHandler.postDelayed(refreshRunnable, 1200L);
            });
        }

        void onBeamConfigChanged() {
            runOnMain(() -> {
                lastAutoBeamAttemptedEndpoint = null;
                lastBeamedEndpoint = null;
                beamOutcomeEndpoint = null;
                beamRequestSeq++;
                beamStatus = WirelessAdbEndpointMonitor.BeamStatus.IDLE;
                beamMessage = "";
                if (!coreActive) {
                    return;
                }
                syncDiscoveryState();
                evaluateAutoBeamAndEmit();
            });
        }

        void triggerManualBeam() {
            runOnMain(() -> {
                if (!coreActive || beamStatus == WirelessAdbEndpointMonitor.BeamStatus.BEAMING) {
                    return;
                }
                syncDiscoveryState();
                WirelessAdbEndpointMonitor.State state = buildState();
                if (!state.beamConfigured
                        || !state.adbEnabled
                        || !state.wifiConnected
                        || !AdbBeamPolicy.isBeamableEndpoint(state.displayIp, state.port, state.tailscaleActive)) {
                    return;
                }
                String endpoint = state.displayIp + ":" + state.port;
                lastAutoBeamAttemptedEndpoint = endpoint;
                startBeam(endpoint);
                emitStateToAll();
            });
        }

        private void runOnMain(Runnable r) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                r.run();
            } else {
                mainHandler.post(r);
            }
        }

        private void syncDiscoveryState() {
            boolean adbEnabled = isWirelessAdbEnabled(appContext);
            boolean wifiConnected = isWifiConnected(appContext);
            if (!adbEnabled || !wifiConnected) {
                lastAutoBeamAttemptedEndpoint = null;
                probeSessionGen++;
                lastProbedCachedPort = 0;
                if (!adbEnabled) {
                    Prefs.setLastAdbPort(appContext, 0);
                }
                if (!adbEnabled || beamStatus == WirelessAdbEndpointMonitor.BeamStatus.BEAMING) {
                    beamRequestSeq++;
                    beamStatus = WirelessAdbEndpointMonitor.BeamStatus.IDLE;
                    beamMessage = "";
                    beamOutcomeEndpoint = null;
                }
                stopDiscovery();
                activeServiceName = null;
                resolvedHostIp = null;
                discoveredPort = 0;
                return;
            }
            startDiscoveryIfNeeded();
            probeCachedPortIfNeeded();
        }

        private void probeCachedPortIfNeeded() {
            if (!coreActive || discoveredPort > 0) {
                return;
            }
            final int cachedPort = Prefs.getLastAdbPort(appContext);
            if (cachedPort <= 0 || cachedPort == lastProbedCachedPort) {
                return;
            }
            lastProbedCachedPort = cachedPort;
            final long sessionGen = probeSessionGen;
            final int gen = activeDiscoveryGen;
            getProbeExecutor().execute(() -> {
                if (sessionGen != probeSessionGen) {
                    return;
                }
                boolean open = isLocalTcpPortOpen(cachedPort);
                mainHandler.post(() -> {
                    if (!coreActive || sessionGen != probeSessionGen || gen != activeDiscoveryGen) {
                        return;
                    }
                    if (!isWirelessAdbEnabled(appContext) || !isWifiConnected(appContext)) {
                        return;
                    }
                    if (open && discoveredPort == 0) {
                        Log.i(TAG, "Verified cached local Wireless ADB port=" + cachedPort);
                        applyDiscoveredPort(cachedPort, null, null);
                    } else if (!open && Prefs.getLastAdbPort(appContext) == cachedPort) {
                        Prefs.setLastAdbPort(appContext, 0);
                    }
                });
            });
        }

        private void applyDiscoveredPort(int port, String hostIp, String serviceName) {
            discoveredPort = port;
            resolvedHostIp = hostIp;
            activeServiceName = serviceName;
            Prefs.setLastAdbPort(appContext, port);
            boolean tsActive = isTailscaleInstalled(appContext)
                    && isTailscaleVpnActive(appContext);
            String newDisplayIp = WirelessAdbPolicy.selectDisplayIp(
                    collectInterfaceInfos(), resolvedHostIp, tsActive);
            String newEndpoint = (newDisplayIp != null && port > 0)
                    ? (newDisplayIp + ":" + port)
                    : null;
            if (beamOutcomeEndpoint != null
                    && !beamOutcomeEndpoint.equals(newEndpoint)) {
                if (beamStatus == WirelessAdbEndpointMonitor.BeamStatus.BEAMING) {
                    beamRequestSeq++;
                }
                beamStatus = WirelessAdbEndpointMonitor.BeamStatus.IDLE;
                beamMessage = "";
                beamOutcomeEndpoint = null;
            }
            evaluateAutoBeamAndEmit();
        }

        private void startDiscoveryIfNeeded() {
            if (!coreActive || discoveryActive || discoveryListener != null) {
                return;
            }
            if (nsdManager == null) {
                nsdManager = (NsdManager) appContext.getSystemService(Context.NSD_SERVICE);
            }
            if (nsdManager == null) {
                return;
            }
            final int gen = ++activeDiscoveryGen;
            final NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
                @Override
                public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                    mainHandler.post(() -> {
                        if (discoveryListener == this && gen == activeDiscoveryGen) {
                            discoveryActive = false;
                            discoveryListener = null;
                        }
                    });
                }

                @Override
                public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                    mainHandler.post(() -> {
                        if (discoveryListener == this && gen == activeDiscoveryGen) {
                            discoveryActive = false;
                            discoveryListener = null;
                        }
                    });
                }

                @Override
                public void onDiscoveryStarted(String serviceType) {
                    mainHandler.post(() -> {
                        if (coreActive && discoveryListener == this && gen == activeDiscoveryGen) {
                            discoveryActive = true;
                        }
                    });
                }

                @Override
                public void onDiscoveryStopped(String serviceType) {
                    mainHandler.post(() -> {
                        if (discoveryListener == this && gen == activeDiscoveryGen) {
                            discoveryActive = false;
                            discoveryListener = null;
                        }
                    });
                }

                @Override
                public void onServiceFound(NsdServiceInfo serviceInfo) {
                    if (serviceInfo == null) return;
                    String type = serviceInfo.getServiceType();
                    if (type == null || !type.contains("_adb-tls-connect")) {
                        return;
                    }
                    final NsdManager.DiscoveryListener expected = this;
                    mainHandler.post(() -> {
                        if (!coreActive || discoveryListener != expected || gen != activeDiscoveryGen) {
                            return;
                        }
                        resolveQueue.addLast(new PendingResolve(serviceInfo, 0));
                        drainResolveQueue();
                    });
                }

                @Override
                public void onServiceLost(NsdServiceInfo serviceInfo) {
                    if (serviceInfo == null) return;
                    final String lostName = serviceInfo.getServiceName();
                    final NsdManager.DiscoveryListener expected = this;
                    mainHandler.post(() -> {
                        if (!coreActive || discoveryListener != expected || gen != activeDiscoveryGen) {
                            return;
                        }
                        if (lostName != null && lostName.equals(activeServiceName)) {
                            activeServiceName = null;
                            resolvedHostIp = null;
                            discoveredPort = 0;
                            if (beamStatus == WirelessAdbEndpointMonitor.BeamStatus.BEAMING) {
                                beamRequestSeq++;
                            }
                            beamStatus = WirelessAdbEndpointMonitor.BeamStatus.IDLE;
                            beamMessage = "";
                            beamOutcomeEndpoint = null;
                            emitStateToAll();
                        }
                    });
                }
            };
            discoveryListener = dl;
            discoveryActive = true;
            try {
                nsdManager.discoverServices(ADB_TLS_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, dl);
            } catch (RuntimeException e) {
                Log.w(TAG, "NSD discoverServices failed", e);
                discoveryActive = false;
                discoveryListener = null;
            }
        }

        private void stopDiscovery() {
            // Do NOT clear inFlightResolveToken here; wait for the matching platform resolve callback
            // so a new discovery session never overlaps an in-flight platform resolveService call.
            activeDiscoveryGen++;
            resolveQueue.clear();
            mainHandler.removeCallbacks(retryResolveRunnable);
            retryPending = false;
            discoveryActive = false;
            NsdManager.DiscoveryListener dl = discoveryListener;
            discoveryListener = null;
            if (nsdManager != null && dl != null) {
                try {
                    nsdManager.stopServiceDiscovery(dl);
                } catch (RuntimeException ignored) {
                }
            }
        }

        private void drainResolveQueue() {
            if (!coreActive
                    || !discoveryActive
                    || inFlightResolveToken != 0L
                    || retryPending
                    || resolveQueue.isEmpty()
                    || nsdManager == null) {
                return;
            }
            final PendingResolve next = resolveQueue.pollFirst();
            if (next == null) {
                return;
            }
            final long token = ++resolveTokenSeq;
            inFlightResolveToken = token;
            final int gen = activeDiscoveryGen;
            try {
                nsdManager.resolveService(next.info, new NsdManager.ResolveListener() {
                    @Override
                    public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                        mainHandler.post(() -> {
                            if (token != inFlightResolveToken) {
                                return;
                            }
                            inFlightResolveToken = 0L;
                            if (!coreActive || !discoveryActive) {
                                return;
                            }
                            if (gen == activeDiscoveryGen
                                    && errorCode == NsdManager.FAILURE_ALREADY_ACTIVE
                                    && next.attempt < MAX_RESOLVE_RETRIES) {
                                resolveQueue.addFirst(new PendingResolve(next.info, next.attempt + 1));
                                retryPending = true;
                                mainHandler.removeCallbacks(retryResolveRunnable);
                                mainHandler.postDelayed(retryResolveRunnable, RESOLVE_RETRY_DELAY_MS);
                                return;
                            }
                            drainResolveQueue();
                        });
                    }

                    @Override
                    public void onServiceResolved(NsdServiceInfo serviceInfo) {
                        mainHandler.post(() -> {
                            if (token != inFlightResolveToken) {
                                return;
                            }
                            inFlightResolveToken = 0L;
                            if (!coreActive || !discoveryActive) {
                                return;
                            }
                            if (gen == activeDiscoveryGen && serviceInfo != null) {
                                InetAddress host = serviceInfo.getHost();
                                int port = serviceInfo.getPort();
                                String svcName = serviceInfo.getServiceName();
                                if (port > 0) {
                                    List<byte[]> localAddrs = collectLocalHostAddresses();
                                    boolean hostMatched = host != null
                                            && WirelessAdbPolicy.matchesLocalHost(host.getAddress(), localAddrs);
                                    if (hostMatched) {
                                        Log.i(TAG, "NSD resolved local Wireless ADB port=" + port
                                                + " host=" + host.getHostAddress());
                                        applyDiscoveredPort(port, host.getHostAddress(), svcName);
                                    } else {
                                        final String candidateHost = host != null ? host.getHostAddress() : null;
                                        final long sessionGen = probeSessionGen;
                                        getProbeExecutor().execute(() -> {
                                            if (sessionGen != probeSessionGen) {
                                                return;
                                            }
                                            if (isLocalTcpPortOpen(port)) {
                                                mainHandler.post(() -> {
                                                    if (!coreActive || !discoveryActive
                                                            || sessionGen != probeSessionGen
                                                            || gen != activeDiscoveryGen) {
                                                        return;
                                                    }
                                                    Log.i(TAG, "NSD resolved Wireless ADB port=" + port
                                                            + " verified via localhost probe");
                                                    applyDiscoveredPort(port, candidateHost, svcName);
                                                });
                                            }
                                        });
                                    }
                                }
                            }
                            drainResolveQueue();
                        });
                    }
                });
            } catch (RuntimeException e) {
                Log.w(TAG, "NSD resolveService failed", e);
                if (inFlightResolveToken == token) {
                    inFlightResolveToken = 0L;
                }
                drainResolveQueue();
            }
        }

        private void registerNetworkCallback() {
            if (networkCallback != null) return;
            connectivityManager = (ConnectivityManager) appContext
                    .getSystemService(Context.CONNECTIVITY_SERVICE);
            if (connectivityManager == null) return;
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    mainHandler.post(SharedMonitorCore.this::refreshNow);
                }

                @Override
                public void onLost(Network network) {
                    mainHandler.post(SharedMonitorCore.this::refreshNow);
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities networkCapabilities) {
                    mainHandler.post(SharedMonitorCore.this::refreshNow);
                }

                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                    mainHandler.post(SharedMonitorCore.this::refreshNow);
                }
            };
            NetworkRequest req = new NetworkRequest.Builder()
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            try {
                connectivityManager.registerNetworkCallback(req, networkCallback);
            } catch (RuntimeException e) {
                Log.w(TAG, "registerNetworkCallback failed", e);
                networkCallback = null;
            }
        }

        private void unregisterNetworkCallback() {
            if (connectivityManager != null && networkCallback != null) {
                try {
                    connectivityManager.unregisterNetworkCallback(networkCallback);
                } catch (RuntimeException ignored) {
                }
                networkCallback = null;
            }
        }

        private void registerAdbObserver() {
            if (adbSettingObserver != null) return;
            Uri uri = Settings.Global.getUriFor(SETTING_ADB_WIFI_ENABLED);
            if (uri == null) return;
            adbSettingObserver = new ContentObserver(mainHandler) {
                @Override
                public void onChange(boolean selfChange) {
                    refreshNow();
                }
            };
            try {
                appContext.getContentResolver().registerContentObserver(uri, false, adbSettingObserver);
            } catch (RuntimeException e) {
                Log.w(TAG, "registerContentObserver failed", e);
                adbSettingObserver = null;
            }
        }

        private void unregisterAdbObserver() {
            if (adbSettingObserver != null) {
                try {
                    appContext.getContentResolver().unregisterContentObserver(adbSettingObserver);
                } catch (RuntimeException ignored) {
                }
                adbSettingObserver = null;
            }
        }

        private WirelessAdbEndpointMonitor.State buildState() {
            boolean tailscaleInstalled = isTailscaleInstalled(appContext);
            boolean tailscaleActive = tailscaleInstalled && isTailscaleVpnActive(appContext);
            boolean adbEnabled = isWirelessAdbEnabled(appContext);
            boolean hasSecurePerm = hasWriteSecureSettings(appContext);
            boolean wifiConnected = isWifiConnected(appContext);
            List<WirelessAdbPolicy.InterfaceAddressInfo> infos = collectInterfaceInfos();
            String displayIp = WirelessAdbPolicy.selectDisplayIp(infos, resolvedHostIp, tailscaleActive);
            int port = (adbEnabled && wifiConnected) ? discoveredPort : 0;
            boolean beamConfigured = Prefs.isAdbBeamConfigured(appContext);
            boolean autoBeamEnabled = Prefs.isAdbAutoBeamEnabled(appContext);
            return new WirelessAdbEndpointMonitor.State(
                    tailscaleInstalled,
                    tailscaleActive,
                    adbEnabled,
                    hasSecurePerm,
                    wifiConnected,
                    displayIp,
                    port,
                    beamConfigured,
                    autoBeamEnabled,
                    beamStatus,
                    beamMessage,
                    lastBeamedEndpoint);
        }

        private boolean maybeStartAutoBeam(WirelessAdbEndpointMonitor.State state) {
            if (!AdbBeamPolicy.shouldAutoBeam(
                    state.autoBeamEnabled,
                    state.beamConfigured,
                    state.tailscaleActive,
                    state.adbEnabled,
                    state.wifiConnected,
                    state.displayIp,
                    state.port,
                    lastAutoBeamAttemptedEndpoint)) {
                return false;
            }
            String endpoint = state.displayIp + ":" + state.port;
            lastAutoBeamAttemptedEndpoint = endpoint;
            startBeam(endpoint);
            return true;
        }

        private void evaluateAutoBeamAndEmit() {
            if (!coreActive || activeMonitors.isEmpty()) {
                return;
            }
            WirelessAdbEndpointMonitor.State state = buildState();
            if (maybeStartAutoBeam(state)) {
                state = buildState();
            }
            deliverStateToAll(state);
        }

        private void startBeam(String endpoint) {
            final String targetHost = Prefs.getAdbBeamHost(appContext);
            final int targetPort = Prefs.getAdbBeamPort(appContext);
            final String token = Prefs.getAdbBeamToken(appContext);
            if (!AdbBeamPolicy.isConfigured(targetHost, targetPort, token)) {
                beamStatus = WirelessAdbEndpointMonitor.BeamStatus.FAILED;
                beamMessage = "Not configured";
                beamOutcomeEndpoint = endpoint;
                return;
            }
            final long reqId = ++beamRequestSeq;
            beamStatus = WirelessAdbEndpointMonitor.BeamStatus.BEAMING;
            beamMessage = "Beaming\u2026";
            beamOutcomeEndpoint = endpoint;
            getBeamExecutor().execute(() -> {
                if (reqId != beamRequestSeq) {
                    return;
                }
                AdbBeamClient.Result res = AdbBeamClient.sendBeam(targetHost, targetPort, token, endpoint);
                mainHandler.post(() -> {
                    if (reqId != beamRequestSeq) {
                        return;
                    }
                    if (!isWirelessAdbEnabled(appContext)) {
                        beamStatus = WirelessAdbEndpointMonitor.BeamStatus.IDLE;
                        beamMessage = "";
                        beamOutcomeEndpoint = null;
                        if (coreActive) {
                            emitStateToAll();
                        }
                        return;
                    }
                    if (res != null && res.ok) {
                        beamStatus = WirelessAdbEndpointMonitor.BeamStatus.BEAMED;
                        beamMessage = res.adbConnected ? "Beamed" : "Beamed (ADB off)";
                        lastBeamedEndpoint = endpoint;
                        beamOutcomeEndpoint = endpoint;
                    } else {
                        beamStatus = WirelessAdbEndpointMonitor.BeamStatus.FAILED;
                        beamMessage = shortError(res);
                        beamOutcomeEndpoint = endpoint;
                    }
                    if (coreActive) {
                        emitStateToAll();
                    }
                });
            });
        }

        private static String shortError(AdbBeamClient.Result res) {
            if (res == null || res.message == null || res.message.isEmpty()) {
                return "Beam failed";
            }
            return res.message.length() <= 32 ? res.message : res.message.substring(0, 32);
        }

        private void emitStateToAll() {
            if (!coreActive || activeMonitors.isEmpty()) {
                return;
            }
            deliverStateToAll(buildState());
        }

        private void deliverStateToAll(WirelessAdbEndpointMonitor.State state) {
            List<WirelessAdbEndpointMonitor> snapshot = new ArrayList<>(activeMonitors);
            for (WirelessAdbEndpointMonitor monitor : snapshot) {
                monitor.deliverState(state);
            }
        }
    }
}
