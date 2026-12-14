package com.klipperkiosk.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.util.Collections;
import java.util.Locale;
import java.util.regex.Pattern;

public final class HostResolver {
    private static final String TAG = "HostResolver";
    private static final String PREFS_NAME = "klipperkiosk_host_cache";
    private static final Pattern IPV4_PATTERN = Pattern.compile("^(\\d{1,3}\\.){3}\\d{1,3}$");

    private HostResolver() {}

    public static final class Result {
        public final String url;
        public final String ip;
        public final String source;
        public final String host;

        public Result(String url, String ip, String source, String host) {
            this.url = url;
            this.ip = ip;
            this.source = source;
            this.host = host;
        }
    }

    public static String getCachedUrl(Context context, String rawUrl) {
        try {
            Uri uri = Uri.parse(rawUrl);
            String host = MdnsResponder.normalizeHost(uri.getHost());
            if (host.isEmpty() || IPV4_PATTERN.matcher(host).matches()
                || "localhost".equalsIgnoreCase(host)) {
                return rawUrl;
            }
            // Prefer live in-memory mDNS cache if available
            MdnsResponder responder = MdnsResponder.getActiveInstance();
            if (responder != null) {
                String liveIp = responder.getFreshCachedIp(host, 0);
                if (liveIp != null && !liveIp.isEmpty()) {
                    return buildUrlWithIp(uri, liveIp);
                }
            }
            SharedPreferences prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            String cachedIp = prefs.getString(host, null);
            if (cachedIp == null || cachedIp.isEmpty()) {
                return null;
            }
            return buildUrlWithIp(uri, cachedIp);
        } catch (Exception ignored) {
            return rawUrl;
        }
    }

    public static String resolveUrlSync(Context context, String rawUrl) {
        return resolveUrlSync(context, rawUrl, false);
    }

    public static String resolveUrlSync(Context context, String rawUrl, boolean forceFresh) {
        try {
            Uri uri = Uri.parse(rawUrl);
            String host = MdnsResponder.normalizeHost(uri.getHost());
            if (host.isEmpty() || IPV4_PATTERN.matcher(host).matches()
                || "localhost".equalsIgnoreCase(host)) {
                return rawUrl;
            }
            String scheme = uri.getScheme() != null ? uri.getScheme() : "http";
            int port = uri.getPort();
            if (port == -1) {
                port = "https".equalsIgnoreCase(scheme) ? 443 : 80;
            }
            String path = uri.getEncodedPath() != null ? uri.getEncodedPath() : "";
            if (uri.getEncodedQuery() != null) {
                path += "?" + uri.getEncodedQuery();
            }
            if (uri.getEncodedFragment() != null) {
                path += "#" + uri.getEncodedFragment();
            }

            Result res = resolveHost(context, host, scheme, port, path, forceFresh);
            return res != null && res.url != null ? res.url : rawUrl;
        } catch (Exception e) {
            Log.w(TAG, "resolveUrlSync failed for " + rawUrl + ": " + e.getMessage());
            if (!forceFresh) {
                String cached = getCachedUrl(context, rawUrl);
                if (cached != null) return cached;
            }
            return rawUrl;
        }
    }

    public static Result resolveHost(Context context, String host, String scheme, int port, String path)
        throws Exception {
        return resolveHost(context, host, scheme, port, path, false);
    }

    public static Result resolveHost(
        Context context, String host, String scheme, int port, String path, boolean forceFresh
    ) throws Exception {
        String finalHost = MdnsResponder.normalizeHost(host);
        String normalizedPath = path == null ? "" : path.trim();
        if (!normalizedPath.isEmpty() && !normalizedPath.startsWith("/")) {
            normalizedPath = "/" + normalizedPath;
        }

        boolean isLocalDomain = finalHost.endsWith(".local");
        String resolvedIp = null;
        String source = "mdns";

        if (isLocalDomain) {
            // For .local hostnames, always query mDNS first instead of blocking on router DNS
            resolvedIp = resolveWithMdns(context, finalHost, forceFresh);
            if (resolvedIp == null || resolvedIp.isEmpty()) {
                resolvedIp = resolveWithSystemDns(finalHost);
                source = "dns";
            }
        } else {
            resolvedIp = resolveWithSystemDns(finalHost);
            source = "dns";
            if (resolvedIp == null || resolvedIp.isEmpty()) {
                resolvedIp = resolveWithMdns(context, finalHost, forceFresh);
                source = "mdns";
            }
        }

        if (resolvedIp == null || resolvedIp.isEmpty()) {
            throw new IllegalStateException("Unable to resolve host: " + finalHost);
        }

        Log.i(TAG, "Resolved " + finalHost + " -> " + resolvedIp + " via " + source);

        if (context != null) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(finalHost, resolvedIp)
                .apply();
        }

        boolean isDefaultPort =
            ("http".equalsIgnoreCase(scheme) && port == 80) ||
            ("https".equalsIgnoreCase(scheme) && port == 443);
        String portPart = isDefaultPort ? "" : ":" + port;
        String resolvedUrl = scheme + "://" + resolvedIp + portPart + normalizedPath;

        return new Result(resolvedUrl, resolvedIp, source, finalHost);
    }

    private static String buildUrlWithIp(Uri uri, String ip) {
        String scheme = uri.getScheme() != null ? uri.getScheme() : "http";
        int port = uri.getPort();
        boolean isDefaultPort = port == -1
            || ("http".equalsIgnoreCase(scheme) && port == 80)
            || ("https".equalsIgnoreCase(scheme) && port == 443);
        String portPart = isDefaultPort ? "" : ":" + port;
        StringBuilder sb = new StringBuilder();
        sb.append(scheme).append("://").append(ip).append(portPart);
        if (uri.getEncodedPath() != null) sb.append(uri.getEncodedPath());
        if (uri.getEncodedQuery() != null) sb.append('?').append(uri.getEncodedQuery());
        if (uri.getEncodedFragment() != null) sb.append('#').append(uri.getEncodedFragment());
        return sb.toString();
    }

    private static String resolveWithSystemDns(String host) {
        try {
            InetAddress[] addresses = InetAddress.getAllByName(host);
            if (addresses != null) {
                for (InetAddress address : addresses) {
                    if (address instanceof Inet4Address && !address.isLoopbackAddress()) {
                        return address.getHostAddress();
                    }
                }
                if (addresses.length > 0 && !addresses[0].isLoopbackAddress()) {
                    return addresses[0].getHostAddress();
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String resolveWithMdns(Context context, String host, boolean forceFresh) {
        String target = MdnsResponder.normalizeHost(host);
        MdnsResponder responder = MdnsResponder.getActiveInstance();

        // 1. Check live mDNS cache from port-5353 listener unless caller demanded a fresh probe
        if (responder != null) {
            if (forceFresh) {
                responder.invalidateHost(target);
            } else {
                String cached = responder.getFreshCachedIp(target, 60_000L);
                if (cached != null) {
                    return cached;
                }
            }

            // 2. Actively query over the shared port-5353 MulticastSocket (receives multicast replies)
            String activeIp = responder.queryActive(target, 1800);
            if (activeIp != null) {
                return activeIp;
            }
        }

        // 3. Fallback: send direct unicast-response (QU=1) mDNS query bound to active Wi-Fi IPv4
        WifiManager.MulticastLock tempLock = null;
        try {
            if (context != null) {
                WifiManager wm = (WifiManager) context.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    tempLock = wm.createMulticastLock("klipperkiosk_resolve");
                    tempLock.setReferenceCounted(false);
                    tempLock.acquire();
                }
            }
            return queryUnicastMdns(target);
        } catch (Exception ignored) {
            return null;
        } finally {
            if (tempLock != null && tempLock.isHeld()) {
                try {
                    tempLock.release();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static String queryUnicastMdns(String host) {
        InetAddress localIpv4 = findActiveIpv4Address();
        try (DatagramSocket socket = localIpv4 != null
            ? new DatagramSocket(new InetSocketAddress(localIpv4, 0))
            : new DatagramSocket()) {

            byte[] quQuery = MdnsResponder.buildARecordQuery(host, true);
            InetAddress mdnsAddress = InetAddress.getByName(MdnsResponder.MDNS_GROUP);
            socket.setSoTimeout(500);

            byte[] buf = new byte[2048];
            for (int attempt = 0; attempt < 3; attempt++) {
                socket.send(new DatagramPacket(quQuery, quQuery.length, mdnsAddress, MdnsResponder.MDNS_PORT));
                long attemptEnd = System.currentTimeMillis() + 500;
                while (System.currentTimeMillis() < attemptEnd) {
                    try {
                        DatagramPacket resp = new DatagramPacket(buf, buf.length);
                        socket.receive(resp);
                        String ip = parseMdnsResponseForExactHost(resp.getData(), resp.getLength(), host);
                        if (ip != null) {
                            return ip;
                        }
                    } catch (SocketTimeoutException ste) {
                        break;
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static InetAddress findActiveIpv4Address() {
        try {
            NetworkInterface nif = MdnsResponder.findActiveIpv4Interface();
            if (nif != null) {
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        return addr;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private static String parseMdnsResponseForExactHost(byte[] data, int len, String host) {
        try {
            if (len < 12) return null;
            int flags = ((data[2] & 0xFF) << 8) | (data[3] & 0xFF);
            // Only inspect DNS responses (QR bit == 1)
            if ((flags & 0x8000) == 0) return null;

            String target = MdnsResponder.normalizeHost(host);
            int qdcount = ((data[4] & 0xFF) << 8) | (data[5] & 0xFF);
            int ancount = ((data[6] & 0xFF) << 8) | (data[7] & 0xFF);
            int nscount = ((data[8] & 0xFF) << 8) | (data[9] & 0xFF);
            int arcount = ((data[10] & 0xFF) << 8) | (data[11] & 0xFF);
            int pos = 12;

            for (int i = 0; i < qdcount; i++) {
                int next = MdnsResponder.readName(data, pos, len, null);
                if (next < 0 || next + 4 > len) return null;
                pos = next + 4;
            }

            int totalRecords = ancount + nscount + arcount;
            for (int i = 0; i < totalRecords; i++) {
                StringBuilder nameBuf = new StringBuilder();
                int next = MdnsResponder.readName(data, pos, len, nameBuf);
                if (next < 0 || next + 10 > len) return null;

                int type = ((data[next] & 0xFF) << 8) | (data[next + 1] & 0xFF);
                long ttlSec = ((long) (data[next + 4] & 0xFF) << 24)
                    | ((long) (data[next + 5] & 0xFF) << 16)
                    | ((long) (data[next + 6] & 0xFF) << 8)
                    | ((long) (data[next + 7] & 0xFF));
                int rdlen = ((data[next + 8] & 0xFF) << 8) | (data[next + 9] & 0xFF);
                pos = next + 10;
                if (pos + rdlen > len) return null;

                if (type == 1 && rdlen == 4 && ttlSec > 0) {
                    String answeredName = MdnsResponder.normalizeHost(nameBuf.toString());
                    if (answeredName.equals(target)) {
                        int b0 = data[pos] & 0xFF;
                        int b1 = data[pos + 1] & 0xFF;
                        int b2 = data[pos + 2] & 0xFF;
                        int b3 = data[pos + 3] & 0xFF;
                        if (b0 != 0 && b0 != 127) {
                            return b0 + "." + b1 + "." + b2 + "." + b3;
                        }
                    }
                }
                pos += rdlen;
            }
            return null;
        } catch (Exception ignored) {
            return null;
        }
    }
}
