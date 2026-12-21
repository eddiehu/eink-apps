package com.epod.utilities;

import android.Manifest;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.provider.Settings;
import android.util.Log;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.List;

/**
 * Static toggle, network-interface, and clipboard helpers for Tailscale and Wireless Debugging.
 * Endpoint discovery and Auto-Beam orchestration live in {@link WirelessAdbEndpointMonitor}.
 */
final class QuickToggleController {
    private static final String TAG = "QuickToggleCtrl";
    private static final String TAILSCALE_PKG = "com.tailscale.ipn";
    private static final String TAILSCALE_RECEIVER = "com.tailscale.ipn.IPNReceiver";
    private static final String ACTION_TAILSCALE_CONNECT = "com.tailscale.ipn.CONNECT_VPN";
    private static final String ACTION_TAILSCALE_DISCONNECT = "com.tailscale.ipn.DISCONNECT_VPN";
    private static final String SETTING_ADB_WIFI_ENABLED = "adb_wifi_enabled";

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
        WirelessAdbEndpointMonitor.onBeamConfigChanged();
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
}
