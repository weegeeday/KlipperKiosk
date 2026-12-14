package com.klipperkiosk.app;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.net.DatagramPacket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * RFC 6762 mDNS responder and passive/active `.local` A-record cache.
 * Advertises this tablet's static `.local` hostname and caches LAN mDNS
 * responses received on 224.0.0.251:5353 for fast, reliable HostResolver lookups.
 */
public class MdnsResponder {
    private static final String TAG = "MdnsResponder";
    public static final String MDNS_GROUP = "224.0.0.251";
    public static final int MDNS_PORT = 5353;

    private static volatile MdnsResponder activeInstance;

    private static final class CachedRecord {
        final String ip;
        final long observedAtMs;
        final long expiresAtMs;

        CachedRecord(String ip, long observedAtMs, long expiresAtMs) {
            this.ip = ip;
            this.observedAtMs = observedAtMs;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private final Context appContext;
    private final String hostname;
    private volatile boolean running = false;
    private volatile MulticastSocket socket;
    private WifiManager.MulticastLock multicastLock;
    private Thread listenerThread;

    private final Map<String, CachedRecord> liveCache = new ConcurrentHashMap<>();
    private final Object cacheLock = new Object();

    public MdnsResponder(Context context, String hostname) {
        this.appContext = context.getApplicationContext();
        this.hostname = normalizeHost(hostname);
    }

    public static MdnsResponder getActiveInstance() {
        return activeInstance;
    }

    public static String normalizeHost(String host) {
        if (host == null) return "";
        String clean = host.trim().toLowerCase(Locale.US);
        while (clean.endsWith(".")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        return clean;
    }

    public String getHostname() {
        return hostname;
    }

    public void start() {
        if (running) return;
        running = true;
        activeInstance = this;
        acquireMulticastLock();

        listenerThread = new Thread(this::runLoop, "KioskMdnsResponder");
        listenerThread.setDaemon(true);
        listenerThread.start();
    }

    public void announceAsync() {
        Thread t = new Thread(this::sendAnnouncement, "KioskMdnsAnnounce");
        t.setDaemon(true);
        t.start();
    }

    public void rebindAsync() {
        Thread t = new Thread(() -> {
            closeSocketQuietly();
            try {
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
            }
            sendAnnouncement();
        }, "KioskMdnsRebind");
        t.setDaemon(true);
        t.start();
    }

    public void stop() {
        running = false;
        if (activeInstance == this) {
            activeInstance = null;
        }
        closeSocketQuietly();
        releaseMulticastLock();
        synchronized (cacheLock) {
            cacheLock.notifyAll();
        }
    }

    public String getFreshCachedIp(String host, long maxAgeMs) {
        String key = normalizeHost(host);
        if (key.isEmpty()) return null;
        CachedRecord rec = liveCache.get(key);
        if (rec == null) return null;
        long now = System.currentTimeMillis();
        if (now > rec.expiresAtMs) return null;
        if (maxAgeMs > 0 && (now - rec.observedAtMs) > maxAgeMs) return null;
        return rec.ip;
    }

    public void invalidateHost(String host) {
        String key = normalizeHost(host);
        if (!key.isEmpty()) {
            liveCache.remove(key);
        }
    }

    public boolean sendQueryPacket(byte[] query) {
        MulticastSocket s = this.socket;
        if (s == null || s.isClosed()) return false;
        try {
            InetAddress group = InetAddress.getByName(MDNS_GROUP);
            s.send(new DatagramPacket(query, query.length, group, MDNS_PORT));
            return true;
        } catch (Exception e) {
            Log.w(TAG, "sendQueryPacket failed: " + e.getMessage());
            return false;
        }
    }

    /**
     * Actively queries for a `.local` A-record via the shared port-5353 multicast socket
     * and waits for a fresh response observed after this call started.
     */
    public String queryActive(String host, long totalTimeoutMs) {
        String key = normalizeHost(host);
        if (key.isEmpty() || !running) return null;

        long startMs = System.currentTimeMillis();
        long deadline = startMs + totalTimeoutMs;
        byte[] qmQuery;
        byte[] quQuery;
        try {
            qmQuery = buildARecordQuery(key, false);
            quQuery = buildARecordQuery(key, true);
        } catch (Exception e) {
            return null;
        }

        // Send up to 3 attempts spaced ~550ms apart to survive Wi-Fi multicast loss
        int attempt = 0;
        while (running && System.currentTimeMillis() < deadline) {
            if (attempt < 3) {
                // Alternate/send both QU and QM so Avahi/Bonjour/systemd-resolved all reply
                sendQueryPacket(quQuery);
                sendQueryPacket(qmQuery);
                attempt++;
            }

            long waitUntil = Math.min(deadline, System.currentTimeMillis() + 550);
            synchronized (cacheLock) {
                while (running) {
                    CachedRecord rec = liveCache.get(key);
                    if (rec != null && rec.observedAtMs >= startMs) {
                        return rec.ip;
                    }
                    long remaining = waitUntil - System.currentTimeMillis();
                    if (remaining <= 0) break;
                    try {
                        cacheLock.wait(remaining);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private void acquireMulticastLock() {
        try {
            WifiManager wm = (WifiManager) appContext.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                if (multicastLock == null) {
                    multicastLock = wm.createMulticastLock("klipperkiosk_mdns");
                    multicastLock.setReferenceCounted(false);
                }
                if (!multicastLock.isHeld()) {
                    multicastLock.acquire();
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseMulticastLock() {
        try {
            if (multicastLock != null && multicastLock.isHeld()) {
                multicastLock.release();
            }
        } catch (Exception ignored) {
        }
    }

    private void closeSocketQuietly() {
        MulticastSocket s = this.socket;
        this.socket = null;
        if (s != null) {
            try {
                s.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void runLoop() {
        byte[] buf = new byte[4096];
        while (running) {
            try {
                acquireMulticastLock();
                InetAddress group = InetAddress.getByName(MDNS_GROUP);
                MulticastSocket s = new MulticastSocket(null);
                s.setReuseAddress(true);
                s.bind(new InetSocketAddress(MDNS_PORT));
                s.setTimeToLive(255);

                NetworkInterface nif = findActiveIpv4Interface();
                if (nif != null) {
                    try {
                        s.setNetworkInterface(nif);
                    } catch (Exception ignored) {
                    }
                    try {
                        s.joinGroup(new InetSocketAddress(group, MDNS_PORT), nif);
                    } catch (Exception e) {
                        s.joinGroup(group);
                    }
                } else {
                    s.joinGroup(group);
                }

                this.socket = s;
                sendAnnouncement();

                while (running && !s.isClosed()) {
                    DatagramPacket packet = new DatagramPacket(buf, buf.length);
                    s.receive(packet);
                    handlePacket(packet, group);
                }
            } catch (Exception e) {
                if (running) {
                    Log.w(TAG, "mDNS listener loop error, restarting: " + e.getMessage());
                }
            } finally {
                closeSocketQuietly();
            }

            if (running) {
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException ignored) {
                }
            }
        }
    }

    private void sendAnnouncement() {
        try {
            byte[] ipBytes = getLocalIpv4Bytes();
            MulticastSocket s = this.socket;
            if (ipBytes == null || s == null || s.isClosed()) return;
            byte[] resp = buildARecordResponse(hostname, ipBytes);
            InetAddress group = InetAddress.getByName(MDNS_GROUP);
            s.send(new DatagramPacket(resp, resp.length, group, MDNS_PORT));
        } catch (Exception ignored) {
        }
    }

    private void handlePacket(DatagramPacket packet, InetAddress group) {
        byte[] data = packet.getData();
        int len = packet.getLength();
        if (len < 12) return;

        int flags = ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);
        boolean isResponse = (flags & 0x8000) != 0;

        if (isResponse) {
            ingestResponseRecords(data, len);
            return;
        }

        // Incoming query (QR == 0): answer if asking for our own hostname
        int qdcount = ((data[4] & 0xFF) << 8) | (data[5] & 0xFF);
        if (qdcount <= 0) return;

        int pos = 12;
        boolean shouldRespond = false;
        boolean unicastRequested = packet.getPort() != MDNS_PORT;

        for (int i = 0; i < qdcount; i++) {
            StringBuilder qname = new StringBuilder();
            int nextPos = readName(data, pos, len, qname);
            if (nextPos < 0 || nextPos + 4 > len) return;
            int qtype = ((data[nextPos] & 0xFF) << 8) | (data[nextPos + 1] & 0xFF);
            int qclass = ((data[nextPos + 2] & 0xFF) << 8) | (data[nextPos + 3] & 0xFF);
            pos = nextPos + 4;

            if (normalizeHost(qname.toString()).equals(hostname) && (qtype == 1 || qtype == 255)) {
                shouldRespond = true;
                if ((qclass & 0x8000) != 0) {
                    unicastRequested = true;
                }
            }
        }

        if (!shouldRespond) return;

        byte[] ipBytes = getLocalIpv4Bytes();
        MulticastSocket s = this.socket;
        if (ipBytes == null || s == null || s.isClosed()) return;

        try {
            byte[] resp = buildARecordResponse(hostname, ipBytes);
            s.send(new DatagramPacket(resp, resp.length, group, MDNS_PORT));
            if (unicastRequested && packet.getAddress() != null) {
                s.send(new DatagramPacket(resp, resp.length, packet.getAddress(), packet.getPort()));
            }
        } catch (Exception ignored) {
        }
    }

    private void ingestResponseRecords(byte[] data, int len) {
        int qdcount = ((data[4] & 0xFF) << 8) | (data[5] & 0xFF);
        int ancount = ((data[6] & 0xFF) << 8) | (data[7] & 0xFF);
        int nscount = ((data[8] & 0xFF) << 8) | (data[9] & 0xFF);
        int arcount = ((data[10] & 0xFF) << 8) | (data[11] & 0xFF);

        int pos = 12;
        for (int i = 0; i < qdcount; i++) {
            int next = readName(data, pos, len, null);
            if (next < 0 || next + 4 > len) return;
            pos = next + 4;
        }

        boolean updated = false;
        long now = System.currentTimeMillis();
        int totalRecords = ancount + nscount + arcount;

        for (int i = 0; i < totalRecords; i++) {
            StringBuilder nameBuf = new StringBuilder();
            int next = readName(data, pos, len, nameBuf);
            if (next < 0 || next + 10 > len) return;

            int type = ((data[next] & 0xFF) << 8) | (data[next + 1] & 0xFF);
            long ttlSec = ((long) (data[next + 4] & 0xFF) << 24)
                | ((long) (data[next + 5] & 0xFF) << 16)
                | ((long) (data[next + 6] & 0xFF) << 8)
                | ((long) (data[next + 7] & 0xFF));
            int rdlen = ((data[next + 8] & 0xFF) << 8) | (data[next + 9] & 0xFF);
            pos = next + 10;
            if (pos + rdlen > len) return;

            if (type == 1 && rdlen == 4) {
                String recHost = normalizeHost(nameBuf.toString());
                int b0 = data[pos] & 0xFF;
                int b1 = data[pos + 1] & 0xFF;
                int b2 = data[pos + 2] & 0xFF;
                int b3 = data[pos + 3] & 0xFF;
                if (!recHost.isEmpty() && b0 != 0 && b0 != 127) {
                    if (ttlSec == 0) {
                        liveCache.remove(recHost);
                    } else {
                        String ip = b0 + "." + b1 + "." + b2 + "." + b3;
                        long clampedTtlMs = Math.max(60_000L, Math.min(ttlSec * 1000L, 300_000L));
                        liveCache.put(recHost, new CachedRecord(ip, now, now + clampedTtlMs));
                        updated = true;
                    }
                }
            }
            pos += rdlen;
        }

        if (updated) {
            synchronized (cacheLock) {
                cacheLock.notifyAll();
            }
        }
    }

    public static byte[] buildARecordQuery(String host, boolean unicastResponse) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{0x00, 0x00, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00});
        for (String p : normalizeHost(host).split("\\.")) {
            if (p.isEmpty()) continue;
            byte[] b = p.getBytes(StandardCharsets.UTF_8);
            out.write(b.length);
            out.write(b);
        }
        out.write(0x00);
        // QTYPE = A (1)
        out.write(new byte[]{0x00, 0x01});
        // QCLASS = IN (1), with QU bit (0x8000) if unicastResponse is requested
        out.write(new byte[]{(byte) (unicastResponse ? 0x80 : 0x00), 0x01});
        return out.toByteArray();
    }

    private static byte[] buildARecordResponse(String host, byte[] ipBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        // Transaction ID = 0
        out.write(new byte[]{0x00, 0x00});
        // Flags = 0x8400 (Standard query response, Authoritative Answer)
        out.write(new byte[]{(byte) 0x84, 0x00});
        // QDCOUNT = 0, ANCOUNT = 1, NSCOUNT = 0, ARCOUNT = 0
        out.write(new byte[]{0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00});

        for (String label : host.split("\\.")) {
            byte[] b = label.getBytes(StandardCharsets.UTF_8);
            out.write(b.length);
            out.write(b);
        }
        out.write(0x00);

        // TYPE = A (1)
        out.write(new byte[]{0x00, 0x01});
        // CLASS = IN (1) with cache-flush bit (0x8001)
        out.write(new byte[]{(byte) 0x80, 0x01});
        // TTL = 120 seconds
        out.write(new byte[]{0x00, 0x00, 0x00, 0x78});
        // RDLENGTH = 4
        out.write(new byte[]{0x00, 0x04});
        // RDATA = IPv4 address
        out.write(ipBytes);

        return out.toByteArray();
    }

    public static int readName(byte[] data, int pos, int len, StringBuilder out) {
        int i = pos;
        int endPos = -1;
        int hops = 0;
        while (i < len && hops < 32) {
            int l = data[i] & 0xFF;
            if (l == 0) {
                return endPos >= 0 ? endPos : i + 1;
            }
            if ((l & 0xC0) == 0xC0) {
                if (i + 1 >= len) return -1;
                if (endPos < 0) endPos = i + 2;
                i = ((l & 0x3F) << 8) | (data[i + 1] & 0xFF);
                hops++;
                continue;
            }
            i++;
            if (i + l > len) return -1;
            if (out != null) {
                if (out.length() > 0) out.append('.');
                out.append(new String(data, i, l, StandardCharsets.UTF_8));
            }
            i += l;
        }
        return -1;
    }

    public static NetworkInterface findActiveIpv4Interface() {
        try {
            NetworkInterface fallback = null;
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback() || !ni.supportsMulticast()) continue;
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        String name = ni.getName().toLowerCase(Locale.US);
                        if (name.startsWith("wlan") || name.startsWith("eth")) {
                            return ni;
                        }
                        if (fallback == null) {
                            fallback = ni;
                        }
                    }
                }
            }
            return fallback;
        } catch (Exception ignored) {
        }
        return null;
    }

    private static byte[] getLocalIpv4Bytes() {
        try {
            NetworkInterface nif = findActiveIpv4Interface();
            if (nif != null) {
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        return addr.getAddress();
                    }
                }
            }
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        return addr.getAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }
}
