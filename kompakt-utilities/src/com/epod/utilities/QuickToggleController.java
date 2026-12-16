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

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * Controller and live NSD/connectivity monitor for Tailscale and Wireless Debugging toggles.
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

    static final class WirelessAdbEndpointMonitor {
        static final class State {
            final boolean tailscaleInstalled;
            final boolean tailscaleActive;
            final boolean adbEnabled;
            final boolean hasSecurePerm;
            final boolean wifiConnected;
            final String displayIp;
            final int port;

            State(
                    boolean tailscaleInstalled,
                    boolean tailscaleActive,
                    boolean adbEnabled,
                    boolean hasSecurePerm,
                    boolean wifiConnected,
                    String displayIp,
                    int port) {
                this.tailscaleInstalled = tailscaleInstalled;
                this.tailscaleActive = tailscaleActive;
                this.adbEnabled = adbEnabled;
                this.hasSecurePerm = hasSecurePerm;
                this.wifiConnected = wifiConnected;
                this.displayIp = displayIp;
                this.port = port;
            }
        }

        interface Listener {
            void onStateChanged(State state);
        }

        private final Context appContext;
        private final Listener listener;
        private final Handler mainHandler = new Handler(Looper.getMainLooper());
        private final ArrayDeque<NsdServiceInfo> resolveQueue = new ArrayDeque<>();

        private boolean started = false;
        private boolean discoveryActive = false;
        private boolean resolving = false;

        private NsdManager nsdManager;
        private NsdManager.DiscoveryListener discoveryListener;
        private ConnectivityManager connectivityManager;
        private ConnectivityManager.NetworkCallback networkCallback;
        private ContentObserver adbSettingObserver;

        private String activeServiceName = null;
        private String resolvedHostIp = null;
        private int discoveredPort = 0;

        private final Runnable refreshRunnable = this::refreshNow;

        WirelessAdbEndpointMonitor(Context context, Listener listener) {
            this.appContext = context.getApplicationContext();
            this.listener = listener;
        }

        void start() {
            if (started) {
                return;
            }
            started = true;
            registerNetworkCallback();
            registerAdbObserver();
            syncDiscoveryState();
            emitState();
        }

        void stop() {
            if (!started) {
                return;
            }
            started = false;
            mainHandler.removeCallbacksAndMessages(null);
            stopDiscovery();
            unregisterNetworkCallback();
            unregisterAdbObserver();
            activeServiceName = null;
            resolvedHostIp = null;
            discoveredPort = 0;
        }

        void refreshNow() {
            if (!started) {
                return;
            }
            syncDiscoveryState();
            emitState();
        }

        void schedulePostToggleRefreshes() {
            if (!started) {
                return;
            }
            mainHandler.removeCallbacks(refreshRunnable);
            refreshNow();
            mainHandler.postDelayed(refreshRunnable, 400L);
            mainHandler.postDelayed(refreshRunnable, 1200L);
        }

        private void syncDiscoveryState() {
            boolean adbEnabled = isWirelessAdbEnabled(appContext);
            boolean wifiConnected = isWifiConnected(appContext);
            if (!adbEnabled || !wifiConnected) {
                stopDiscovery();
                activeServiceName = null;
                resolvedHostIp = null;
                discoveredPort = 0;
                return;
            }
            startDiscoveryIfNeeded();
        }

        private void startDiscoveryIfNeeded() {
            if (!started || discoveryActive || discoveryListener != null) {
                return;
            }
            if (nsdManager == null) {
                nsdManager = (NsdManager) appContext.getSystemService(Context.NSD_SERVICE);
            }
            if (nsdManager == null) {
                return;
            }
            final NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
                @Override
                public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                    mainHandler.post(() -> {
                        if (discoveryListener == this) {
                            discoveryActive = false;
                            discoveryListener = null;
                        }
                    });
                }

                @Override
                public void onStopDiscoveryFailed(String serviceType, int errorCode) {
                    mainHandler.post(() -> {
                        if (discoveryListener == this) {
                            discoveryActive = false;
                            discoveryListener = null;
                        }
                    });
                }

                @Override
                public void onDiscoveryStarted(String serviceType) {
                    mainHandler.post(() -> {
                        if (started && discoveryListener == this) {
                            discoveryActive = true;
                        }
                    });
                }

                @Override
                public void onDiscoveryStopped(String serviceType) {
                    mainHandler.post(() -> {
                        if (discoveryListener == this) {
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
                        if (!started || discoveryListener != expected) {
                            return;
                        }
                        resolveQueue.addLast(serviceInfo);
                        drainResolveQueue();
                    });
                }

                @Override
                public void onServiceLost(NsdServiceInfo serviceInfo) {
                    if (serviceInfo == null) return;
                    final String lostName = serviceInfo.getServiceName();
                    final NsdManager.DiscoveryListener expected = this;
                    mainHandler.post(() -> {
                        if (!started || discoveryListener != expected) {
                            return;
                        }
                        if (lostName != null && lostName.equals(activeServiceName)) {
                            activeServiceName = null;
                            resolvedHostIp = null;
                            discoveredPort = 0;
                            emitState();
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
            resolveQueue.clear();
            resolving = false;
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
            if (!started || !discoveryActive || resolving || resolveQueue.isEmpty() || nsdManager == null) {
                return;
            }
            final NsdServiceInfo next = resolveQueue.pollFirst();
            if (next == null) {
                return;
            }
            resolving = true;
            final NsdManager.DiscoveryListener expectedDiscovery = discoveryListener;
            try {
                nsdManager.resolveService(next, new NsdManager.ResolveListener() {
                    @Override
                    public void onResolveFailed(NsdServiceInfo serviceInfo, int errorCode) {
                        mainHandler.post(() -> {
                            resolving = false;
                            if (started && discoveryActive && discoveryListener == expectedDiscovery) {
                                drainResolveQueue();
                            }
                        });
                    }

                    @Override
                    public void onServiceResolved(NsdServiceInfo serviceInfo) {
                        mainHandler.post(() -> {
                            resolving = false;
                            if (!started || !discoveryActive || discoveryListener != expectedDiscovery) {
                                return;
                            }
                            if (serviceInfo != null) {
                                InetAddress host = serviceInfo.getHost();
                                int port = serviceInfo.getPort();
                                if (host != null && port > 0) {
                                    List<byte[]> localAddrs = collectLocalHostAddresses();
                                    if (WirelessAdbPolicy.matchesLocalHost(host.getAddress(), localAddrs)) {
                                        discoveredPort = port;
                                        resolvedHostIp = host.getHostAddress();
                                        activeServiceName = serviceInfo.getServiceName();
                                        emitState();
                                    }
                                }
                            }
                            drainResolveQueue();
                        });
                    }
                });
            } catch (RuntimeException e) {
                Log.w(TAG, "NSD resolveService failed", e);
                resolving = false;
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
                    mainHandler.post(WirelessAdbEndpointMonitor.this::refreshNow);
                }

                @Override
                public void onLost(Network network) {
                    mainHandler.post(WirelessAdbEndpointMonitor.this::refreshNow);
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities networkCapabilities) {
                    mainHandler.post(WirelessAdbEndpointMonitor.this::refreshNow);
                }

                @Override
                public void onLinkPropertiesChanged(Network network, LinkProperties linkProperties) {
                    mainHandler.post(WirelessAdbEndpointMonitor.this::refreshNow);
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

        private void emitState() {
            if (!started || listener == null) {
                return;
            }
            boolean tailscaleInstalled = isTailscaleInstalled(appContext);
            boolean tailscaleActive = tailscaleInstalled && isTailscaleVpnActive(appContext);
            boolean adbEnabled = isWirelessAdbEnabled(appContext);
            boolean hasSecurePerm = hasWriteSecureSettings(appContext);
            boolean wifiConnected = isWifiConnected(appContext);
            List<WirelessAdbPolicy.InterfaceAddressInfo> infos = collectInterfaceInfos();
            String displayIp = WirelessAdbPolicy.selectDisplayIp(infos, resolvedHostIp, tailscaleActive);
            int port = (adbEnabled && wifiConnected) ? discoveredPort : 0;
            listener.onStateChanged(new State(
                    tailscaleInstalled,
                    tailscaleActive,
                    adbEnabled,
                    hasSecurePerm,
                    wifiConnected,
                    displayIp,
                    port));
        }
    }
}
