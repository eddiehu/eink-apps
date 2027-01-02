package com.epod.utilities;

import android.content.Context;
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

import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Ref-counted process-wide NSD & connectivity monitor for Wireless ADB endpoints and Auto-Beam.
 * Overlapping surfaces (Activity + A11y sheet) share {@link SharedMonitorCore} so Android 12's
 * single-slot {@link NsdManager} resolver never receives concurrent resolve calls.
 */
final class WirelessAdbEndpointMonitor {
    private static final String TAG = "QuickToggleCtrl";
    private static final String SETTING_ADB_WIFI_ENABLED = "adb_wifi_enabled";
    private static final String ADB_TLS_SERVICE_TYPE = "_adb-tls-connect._tcp.";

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
        final boolean beamWarning;
        final String beamMessage;
        final String lastBeamedEndpoint;
        final Map<String, String> beamTargetStatuses;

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
                boolean beamWarning,
                String beamMessage,
                String lastBeamedEndpoint,
                Map<String, String> beamTargetStatuses) {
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
            this.beamWarning = beamWarning;
            this.beamMessage = beamMessage != null ? beamMessage : "";
            this.lastBeamedEndpoint = lastBeamedEndpoint;
            this.beamTargetStatuses = beamTargetStatuses != null && !beamTargetStatuses.isEmpty()
                    ? Collections.unmodifiableMap(new LinkedHashMap<>(beamTargetStatuses))
                    : Collections.emptyMap();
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

    static void onBeamConfigChanged() {
        SharedMonitorCore core = getCoreOrNull();
        if (core != null) {
            core.onBeamConfigChanged();
        }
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
        // non-zero means a platform resolve call is still in flight (guarded by 10 s watchdog).
        private final WirelessAdbPolicy.ResolveSlotState resolveSlot = new WirelessAdbPolicy.ResolveSlotState();
        private Runnable inFlightResolveWatchdog = null;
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
        private BeamStatus beamStatus = BeamStatus.IDLE;
        private boolean beamWarning = false;
        private String beamMessage = "";
        private String lastBeamedEndpoint = null;
        private String beamOutcomeEndpoint = null;
        private final Map<String, String> beamTargetStatuses = new LinkedHashMap<>();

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
                State state = buildState();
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
                    if (beamStatus == BeamStatus.BEAMING) {
                        beamRequestSeq++;
                        beamStatus = BeamStatus.IDLE;
                        beamWarning = false;
                        beamMessage = "";
                        beamOutcomeEndpoint = null;
                        beamTargetStatuses.clear();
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
                beamStatus = BeamStatus.IDLE;
                beamWarning = false;
                beamMessage = "";
                beamTargetStatuses.clear();
                if (!coreActive) {
                    return;
                }
                syncDiscoveryState();
                evaluateAutoBeamAndEmit();
            });
        }

        void triggerManualBeam() {
            runOnMain(() -> {
                if (!coreActive || beamStatus == BeamStatus.BEAMING) {
                    return;
                }
                syncDiscoveryState();
                State state = buildState();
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
            boolean adbEnabled = QuickToggleController.isWirelessAdbEnabled(appContext);
            boolean wifiConnected = QuickToggleController.isWifiConnected(appContext);
            if (!adbEnabled || !wifiConnected) {
                lastAutoBeamAttemptedEndpoint = null;
                probeSessionGen++;
                lastProbedCachedPort = 0;
                if (!adbEnabled) {
                    Prefs.setLastAdbPort(appContext, 0);
                }
                if (!adbEnabled || beamStatus == BeamStatus.BEAMING) {
                    beamRequestSeq++;
                    beamStatus = BeamStatus.IDLE;
                    beamWarning = false;
                    beamMessage = "";
                    beamOutcomeEndpoint = null;
                    beamTargetStatuses.clear();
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
                boolean open = QuickToggleController.isLocalTcpPortOpen(cachedPort);
                mainHandler.post(() -> {
                    if (!coreActive || sessionGen != probeSessionGen || gen != activeDiscoveryGen) {
                        return;
                    }
                    if (!QuickToggleController.isWirelessAdbEnabled(appContext)
                            || !QuickToggleController.isWifiConnected(appContext)) {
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
            boolean tsActive = QuickToggleController.isTailscaleInstalled(appContext)
                    && QuickToggleController.isTailscaleVpnActive(appContext);
            String newDisplayIp = WirelessAdbPolicy.selectDisplayIp(
                    QuickToggleController.collectInterfaceInfos(), resolvedHostIp, tsActive);
            String newEndpoint = (newDisplayIp != null && port > 0)
                    ? (newDisplayIp + ":" + port)
                    : null;
            if (beamOutcomeEndpoint != null
                    && !beamOutcomeEndpoint.equals(newEndpoint)) {
                if (beamStatus == BeamStatus.BEAMING) {
                    beamRequestSeq++;
                }
                beamStatus = BeamStatus.IDLE;
                beamWarning = false;
                beamMessage = "";
                beamOutcomeEndpoint = null;
                beamTargetStatuses.clear();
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
                            if (beamStatus == BeamStatus.BEAMING) {
                                beamRequestSeq++;
                            }
                            beamStatus = BeamStatus.IDLE;
                            beamWarning = false;
                            beamMessage = "";
                            beamOutcomeEndpoint = null;
                            beamTargetStatuses.clear();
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

        private void cancelInFlightResolveWatchdog() {
            if (inFlightResolveWatchdog != null) {
                mainHandler.removeCallbacks(inFlightResolveWatchdog);
                inFlightResolveWatchdog = null;
            }
        }

        private void drainResolveQueue() {
            if (!coreActive
                    || !discoveryActive
                    || !resolveSlot.isIdle()
                    || retryPending
                    || resolveQueue.isEmpty()
                    || nsdManager == null) {
                return;
            }
            final PendingResolve next = resolveQueue.pollFirst();
            if (next == null) {
                return;
            }
            final long token = resolveSlot.beginResolve();
            final int gen = activeDiscoveryGen;
            final Runnable watchdog = new Runnable() {
                @Override
                public void run() {
                    if (!resolveSlot.onWatchdogTimeout(token)) {
                        return;
                    }
                    if (inFlightResolveWatchdog == this) {
                        inFlightResolveWatchdog = null;
                    }
                    Log.w(TAG, "NSD resolveService timed out after "
                            + WirelessAdbPolicy.RESOLVE_WATCHDOG_TIMEOUT_MS + " ms (token=" + token + ")");
                    if (coreActive && discoveryActive) {
                        drainResolveQueue();
                    }
                }
            };
            cancelInFlightResolveWatchdog();
            inFlightResolveWatchdog = watchdog;
            mainHandler.postDelayed(watchdog, WirelessAdbPolicy.RESOLVE_WATCHDOG_TIMEOUT_MS);
            try {
                nsdManager.resolveService(next.info, new NsdManager.ResolveListener() {
                    @Override
                    public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                        mainHandler.post(() -> {
                            if (!resolveSlot.completeResolve(token)) {
                                return;
                            }
                            cancelInFlightResolveWatchdog();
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
                            if (!resolveSlot.completeResolve(token)) {
                                return;
                            }
                            cancelInFlightResolveWatchdog();
                            if (!coreActive || !discoveryActive) {
                                return;
                            }
                            if (gen == activeDiscoveryGen && serviceInfo != null) {
                                InetAddress host = serviceInfo.getHost();
                                int port = serviceInfo.getPort();
                                String svcName = serviceInfo.getServiceName();
                                if (port > 0) {
                                    List<byte[]> localAddrs = QuickToggleController.collectLocalHostAddresses();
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
                                            if (QuickToggleController.isLocalTcpPortOpen(port)) {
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
                if (resolveSlot.completeResolve(token)) {
                    cancelInFlightResolveWatchdog();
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

        private State buildState() {
            boolean tailscaleInstalled = QuickToggleController.isTailscaleInstalled(appContext);
            boolean tailscaleActive = tailscaleInstalled && QuickToggleController.isTailscaleVpnActive(appContext);
            boolean adbEnabled = QuickToggleController.isWirelessAdbEnabled(appContext);
            boolean hasSecurePerm = QuickToggleController.hasWriteSecureSettings(appContext);
            boolean wifiConnected = QuickToggleController.isWifiConnected(appContext);
            List<WirelessAdbPolicy.InterfaceAddressInfo> infos = QuickToggleController.collectInterfaceInfos();
            String displayIp = WirelessAdbPolicy.selectDisplayIp(infos, resolvedHostIp, tailscaleActive);
            int port = (adbEnabled && wifiConnected) ? discoveredPort : 0;
            boolean beamConfigured = Prefs.isAdbBeamConfigured(appContext);
            boolean autoBeamEnabled = Prefs.isAdbAutoBeamEnabled(appContext);
            return new State(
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
                    beamWarning,
                    beamMessage,
                    lastBeamedEndpoint,
                    beamTargetStatuses);
        }

        private boolean maybeStartAutoBeam(State state) {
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
            State state = buildState();
            if (maybeStartAutoBeam(state)) {
                state = buildState();
            }
            deliverStateToAll(state);
        }

        private void startBeam(String endpoint) {
            final List<AdbBeamPolicy.Target> targets = Prefs.getAdbBeamTargets(appContext);
            if (!AdbBeamPolicy.hasValidTargets(targets)) {
                beamStatus = BeamStatus.FAILED;
                beamWarning = false;
                beamMessage = "Not configured";
                beamOutcomeEndpoint = endpoint;
                beamTargetStatuses.clear();
                return;
            }
            final long reqId = ++beamRequestSeq;
            beamStatus = BeamStatus.BEAMING;
            beamWarning = false;
            beamMessage = targets.size() > 1
                    ? ("Beaming 0/" + targets.size() + "\u2026")
                    : "Beaming\u2026";
            beamOutcomeEndpoint = endpoint;
            beamTargetStatuses.clear();
            for (AdbBeamPolicy.Target target : targets) {
                beamTargetStatuses.put(target.host, "Beaming\u2026");
            }
            getBeamExecutor().execute(() -> {
                if (reqId != beamRequestSeq) {
                    return;
                }
                AdbBeamClient.BatchSummary summary = AdbBeamClient.sendBeamBatch(
                        targets,
                        endpoint,
                        (completedCount, totalCount, outcome) -> mainHandler.post(() -> {
                            if (reqId != beamRequestSeq || !coreActive) {
                                return;
                            }
                            if (outcome != null && outcome.target != null) {
                                beamTargetStatuses.put(outcome.target.host, outcome.shortStatus());
                            }
                            if (beamStatus == BeamStatus.BEAMING && totalCount > 1 && completedCount < totalCount) {
                                beamMessage = "Beaming " + completedCount + "/" + totalCount + "\u2026";
                            }
                            emitStateToAll();
                        }));
                mainHandler.post(() -> {
                    if (reqId != beamRequestSeq) {
                        return;
                    }
                    if (!QuickToggleController.isWirelessAdbEnabled(appContext)) {
                        beamStatus = BeamStatus.IDLE;
                        beamWarning = false;
                        beamMessage = "";
                        beamOutcomeEndpoint = null;
                        beamTargetStatuses.clear();
                        if (coreActive) {
                            emitStateToAll();
                        }
                        return;
                    }
                    beamTargetStatuses.clear();
                    for (AdbBeamClient.TargetResult tr : summary.results) {
                        if (tr != null && tr.target != null) {
                            beamTargetStatuses.put(tr.target.host, tr.shortStatus());
                        }
                    }
                    if (summary.anyOk) {
                        beamStatus = BeamStatus.BEAMED;
                        beamWarning = summary.adbOffWarning;
                        beamMessage = summary.summaryMessage;
                        lastBeamedEndpoint = endpoint;
                        beamOutcomeEndpoint = endpoint;
                    } else {
                        beamStatus = BeamStatus.FAILED;
                        beamWarning = false;
                        beamMessage = summary.summaryMessage;
                        beamOutcomeEndpoint = endpoint;
                    }
                    if (coreActive) {
                        emitStateToAll();
                    }
                });
            });
        }

        private void emitStateToAll() {
            if (!coreActive || activeMonitors.isEmpty()) {
                return;
            }
            deliverStateToAll(buildState());
        }

        private void deliverStateToAll(State state) {
            List<WirelessAdbEndpointMonitor> snapshot = new ArrayList<>(activeMonitors);
            for (WirelessAdbEndpointMonitor monitor : snapshot) {
                monitor.deliverState(state);
            }
        }
    }
}
