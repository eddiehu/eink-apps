package com.epod.adbbeam;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.os.Build;
import android.util.Log;

import com.epod.utilities.WirelessAdbPolicy;

import java.net.InetAddress;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bounded, one-shot local Wireless ADB (_adb-tls-connect._tcp.) port resolver.
 * Uses NsdManager (API 34+ registerServiceInfoCallback with API 30-33 resolveService fallback)
 * and strictly verifies discovered services belong to this device before returning a port.
 */
final class LocalAdbPortResolver {
    private static final String TAG = "AdbBeamResolver";
    private static final String ADB_TLS_SERVICE_TYPE = "_adb-tls-connect._tcp.";

    // Shared daemon executor with DiscardPolicy so late asynchronous NsdManager callbacks
    // after unregisterServiceInfoCallback() never throw RejectedExecutionException on NsdService's thread.
    private static final ThreadPoolExecutor NSD_CALLBACK_EXECUTOR = createNsdExecutor();

    private LocalAdbPortResolver() {}

    private static ThreadPoolExecutor createNsdExecutor() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                0,
                1,
                10L,
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "adb-beam-nsd");
                    t.setDaemon(true);
                    return t;
                },
                new ThreadPoolExecutor.DiscardPolicy());
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    static int resolveLocalPort(Context context, long timeoutMs) {
        Context appContext = context.getApplicationContext();
        NsdManager nsdManager = (NsdManager) appContext.getSystemService(Context.NSD_SERVICE);
        if (nsdManager != null) {
            int discovered = discoverViaNsd(nsdManager, timeoutMs);
            if (discovered > 0) {
                BeamPrefs.setLastAdbPort(appContext, discovered);
                return discovered;
            }
        }
        int cached = BeamPrefs.getLastAdbPort(appContext);
        if (cached > 0 && NetworkInspect.isLocalTcpPortOpen(cached)) {
            Log.i(TAG, "Verified cached local Wireless ADB port=" + cached);
            return cached;
        }
        if (cached > 0) {
            BeamPrefs.setLastAdbPort(appContext, 0);
        }
        return 0;
    }

    private static int discoverViaNsd(NsdManager nsdManager, long timeoutMs) {
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicInteger foundPort = new AtomicInteger(0);
        final AtomicBoolean closed = new AtomicBoolean(false);
        final List<byte[]> localAddrs = NetworkInspect.collectLocalHostAddresses();

        final List<Object> registeredInfoCallbacks = new ArrayList<>();
        final Object legacyLock = new Object();
        final ArrayDeque<NsdServiceInfo> legacyQueue = new ArrayDeque<>();
        final boolean[] legacyResolving = new boolean[]{false};

        final NsdManager.DiscoveryListener discoveryListener = new NsdManager.DiscoveryListener() {
            @Override
            public void onStartDiscoveryFailed(String serviceType, int errorCode) {
                Log.w(TAG, "NSD startDiscoveryFailed code=" + errorCode);
                latch.countDown();
            }

            @Override
            public void onStopDiscoveryFailed(String serviceType, int errorCode) {}

            @Override
            public void onDiscoveryStarted(String serviceType) {}

            @Override
            public void onDiscoveryStopped(String serviceType) {}

            @Override
            public void onServiceFound(NsdServiceInfo serviceInfo) {
                if (closed.get() || foundPort.get() > 0 || serviceInfo == null) {
                    return;
                }
                String type = serviceInfo.getServiceType();
                if (type == null || !type.contains("_adb-tls-connect")) {
                    return;
                }
                if (Build.VERSION.SDK_INT >= 34) {
                    registerInfoCallbackApi34(
                            nsdManager,
                            serviceInfo,
                            NSD_CALLBACK_EXECUTOR,
                            registeredInfoCallbacks,
                            localAddrs,
                            closed,
                            foundPort,
                            latch);
                } else {
                    enqueueLegacyResolve(
                            nsdManager,
                            serviceInfo,
                            legacyLock,
                            legacyQueue,
                            legacyResolving,
                            localAddrs,
                            closed,
                            foundPort,
                            latch);
                }
            }

            @Override
            public void onServiceLost(NsdServiceInfo serviceInfo) {}
        };

        boolean discoveryStarted = false;
        try {
            nsdManager.discoverServices(ADB_TLS_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener);
            discoveryStarted = true;
            latch.await(Math.max(250L, timeoutMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException e) {
            Log.w(TAG, "NSD discoverServices failed", e);
        } finally {
            if (Build.VERSION.SDK_INT >= 34) {
                unregisterAllCallbacksApi34(nsdManager, registeredInfoCallbacks, closed);
            } else {
                closed.set(true);
            }
            if (discoveryStarted) {
                try {
                    nsdManager.stopServiceDiscovery(discoveryListener);
                } catch (RuntimeException ignored) {
                }
            }
        }
        return foundPort.get();
    }

    private static void registerInfoCallbackApi34(
            NsdManager nsdManager,
            NsdServiceInfo serviceInfo,
            Executor executor,
            List<Object> registeredCallbacks,
            List<byte[]> localAddrs,
            AtomicBoolean closed,
            AtomicInteger foundPort,
            CountDownLatch latch) {
        NsdManager.ServiceInfoCallback cb = new NsdManager.ServiceInfoCallback() {
            @Override
            public void onServiceInfoCallbackRegistrationFailed(int errorCode) {}

            @Override
            public void onServiceUpdated(NsdServiceInfo info) {
                if (closed.get() || foundPort.get() > 0 || info == null) {
                    return;
                }
                int port = info.getPort();
                if (port <= 0 || port > 65535) {
                    return;
                }
                List<InetAddress> addrs = info.getHostAddresses();
                boolean matched = false;
                if (addrs != null && !addrs.isEmpty()) {
                    for (InetAddress addr : addrs) {
                        if (addr != null && WirelessAdbPolicy.matchesLocalHost(addr.getAddress(), localAddrs)) {
                            matched = true;
                            break;
                        }
                    }
                    if (!matched) {
                        return;
                    }
                }
                if (NetworkInspect.isLocalTcpPortOpen(port)) {
                    if (foundPort.compareAndSet(0, port)) {
                        Log.i(TAG, "NSD(34+) resolved local Wireless ADB port=" + port);
                        latch.countDown();
                    }
                }
            }

            @Override
            public void onServiceLost() {}

            @Override
            public void onServiceInfoCallbackUnregistered() {}
        };
        synchronized (registeredCallbacks) {
            if (closed.get()) {
                return;
            }
            try {
                nsdManager.registerServiceInfoCallback(serviceInfo, executor, cb);
                registeredCallbacks.add(cb);
            } catch (RuntimeException e) {
                Log.w(TAG, "registerServiceInfoCallback failed", e);
            }
        }
    }

    private static void unregisterAllCallbacksApi34(
            NsdManager nsdManager, List<Object> registeredCallbacks, AtomicBoolean closed) {
        List<Object> copy;
        synchronized (registeredCallbacks) {
            closed.set(true);
            copy = new ArrayList<>(registeredCallbacks);
            registeredCallbacks.clear();
        }
        for (Object obj : copy) {
            if (obj instanceof NsdManager.ServiceInfoCallback) {
                try {
                    nsdManager.unregisterServiceInfoCallback((NsdManager.ServiceInfoCallback) obj);
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    @SuppressWarnings("deprecation")
    private static void enqueueLegacyResolve(
            NsdManager nsdManager,
            NsdServiceInfo serviceInfo,
            Object lock,
            ArrayDeque<NsdServiceInfo> queue,
            boolean[] resolving,
            List<byte[]> localAddrs,
            AtomicBoolean closed,
            AtomicInteger foundPort,
            CountDownLatch latch) {
        synchronized (lock) {
            if (closed.get() || foundPort.get() > 0) {
                return;
            }
            queue.addLast(serviceInfo);
            if (resolving[0]) {
                return;
            }
            resolving[0] = true;
        }
        drainLegacyQueue(nsdManager, lock, queue, resolving, localAddrs, closed, foundPort, latch);
    }

    @SuppressWarnings("deprecation")
    private static void drainLegacyQueue(
            NsdManager nsdManager,
            Object lock,
            ArrayDeque<NsdServiceInfo> queue,
            boolean[] resolving,
            List<byte[]> localAddrs,
            AtomicBoolean closed,
            AtomicInteger foundPort,
            CountDownLatch latch) {
        NsdServiceInfo next;
        synchronized (lock) {
            if (closed.get() || foundPort.get() > 0 || queue.isEmpty()) {
                resolving[0] = false;
                return;
            }
            next = queue.pollFirst();
        }
        try {
            nsdManager.resolveService(next, new NsdManager.ResolveListener() {
                @Override
                public void onResolveFailed(NsdServiceInfo info, int errorCode) {
                    drainLegacyQueue(nsdManager, lock, queue, resolving, localAddrs, closed, foundPort, latch);
                }

                @Override
                public void onServiceResolved(NsdServiceInfo info) {
                    if (!closed.get() && foundPort.get() == 0 && info != null) {
                        int port = info.getPort();
                        InetAddress host = info.getHost();
                        boolean hostMatched = host != null
                                && WirelessAdbPolicy.matchesLocalHost(host.getAddress(), localAddrs);
                        if (port > 0 && port <= 65535 && (hostMatched || host == null)
                                && NetworkInspect.isLocalTcpPortOpen(port)) {
                            if (foundPort.compareAndSet(0, port)) {
                                Log.i(TAG, "NSD resolved local Wireless ADB port=" + port);
                                latch.countDown();
                            }
                        }
                    }
                    drainLegacyQueue(nsdManager, lock, queue, resolving, localAddrs, closed, foundPort, latch);
                }
            });
        } catch (RuntimeException e) {
            drainLegacyQueue(nsdManager, lock, queue, resolving, localAddrs, closed, foundPort, latch);
        }
    }
}
