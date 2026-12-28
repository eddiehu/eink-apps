package com.epod.adbbeam;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.provider.Settings;

import com.epod.utilities.WirelessAdbPolicy;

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
 * Lightweight Android network and Wireless ADB state inspection utilities.
 */
final class NetworkInspect {
    private static final String SETTING_ADB_WIFI_ENABLED = "adb_wifi_enabled";

    private NetworkInspect() {}

    static boolean isWirelessAdbEnabled(Context context) {
        if (context == null) return false;
        return Settings.Global.getInt(context.getContentResolver(), SETTING_ADB_WIFI_ENABLED, 0) == 1;
    }

    @SuppressWarnings("deprecation")
    static boolean isWifiConnected(Context context) {
        if (context == null) return false;
        ConnectivityManager cm = (ConnectivityManager) context.getApplicationContext()
                .getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        Network active = cm.getActiveNetwork();
        if (active != null) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(active);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return true;
            }
        }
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

    @SuppressWarnings("deprecation")
    static boolean isVpnActive(Context context) {
        if (context == null) return false;
        ConnectivityManager cm = (ConnectivityManager) context.getApplicationContext()
                .getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm == null) return false;
        Network active = cm.getActiveNetwork();
        if (active != null) {
            NetworkCapabilities caps = cm.getNetworkCapabilities(active);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
                return true;
            }
        }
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

    static String findTailscaleIp() {
        return WirelessAdbPolicy.findTailscaleIp(collectInterfaceInfos());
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
