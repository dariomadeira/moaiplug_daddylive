package com.infomak.moai.daddylive;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Plan B para redes donde el DNS del dispositivo rechaza los dominios de
 * DaddyLive (visto 2026-12-02: el router respondía "Query refused" para
 * thedaddy.li/.pk, dembed.st y el CDN *.7odxv0l067ka.net).
 *
 * Cuando [Http] no puede resolver un host, esta clase:
 *   1. resuelve el host con DNS-over-HTTPS por IP (1.1.1.1 / 8.8.8.8), sin
 *      depender del DNS del sistema;
 *   2. conecta el socket directamente a la IP y hace TLS con SNI y cabecera
 *      Host del hostname real, así el CDN y el sitio responden igual que con
 *      DNS normal;
 *   3. habla HTTP/1.1 a mano (GET, redirecciones, Content-Length, chunked y
 *      gzip), porque HttpURLConnection no permite inyectar la IP.
 *
 * Solo se usa como fallback: si el DNS funciona, todo sigue por [Http].
 */
final class Doh {

    private static final long TTL_MS = 10L * 60L * 1000L;
    private static final long NEGATIVE_MS = 30L * 1000L;
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_CACHE = 512;

    private static final Pattern ANSWER_RE = Pattern.compile(
        "\"type\"\\s*:\\s*1[^{}]*?\"data\"\\s*:\\s*\"([0-9.]+)\"");

    private static final class Entry {
        final String ip;
        final long at;

        Entry(String ip, long at) {
            this.ip = ip;
            this.at = at;
        }

        boolean fresh(long now) {
            return now - at < (ip != null ? TTL_MS : NEGATIVE_MS);
        }
    }

    private static final ConcurrentHashMap<String, Entry> CACHE =
        new ConcurrentHashMap<String, Entry>();

    private Doh() {
    }

    /** ¿Este host ya se resolvió por DoH? Evita re-golpear un DNS bloqueado. */
    static boolean hasCachedIp(String url) {
        String host = hostOf(url);
        if (host == null || isIpLiteral(host)) {
            return false;
        }
        Entry cached = CACHE.get(host);
        return cached != null && cached.ip != null && cached.fresh(System.currentTimeMillis());
    }

    private static String hostOf(String url) {
        if (url == null) {
            return null;
        }
        try {
            return URI.create(url).getHost();
        } catch (Exception e) {
            return null;
        }
    }

    /** ¿La excepción es un fallo de resolución DNS (no un timeout ni un 4xx)? */
    static boolean isDnsFailure(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof java.net.UnknownHostException) {
                return true;
            }
            String m = t.getMessage();
            if (m == null) {
                continue;
            }
            String low = m.toLowerCase(Locale.US);
            if (low.contains("unable to resolve host")
                    || low.contains("no address associated")
                    || low.contains("nodename nor servname")
                    || low.contains("name or service not known")
                    || low.contains("unknownhost")) {
                return true;
            }
        }
        return false;
    }

    /** Igual que [Http#getResponse] pero resolviendo por DoH y conectando por IP. */
    static Http.Response getResponse(String url, Map<String, String> headers,
        boolean readBody, int readTimeoutMs) {
        try {
            return request(url, headers, readBody, readTimeoutMs, 0);
        } catch (IOException e) {
            throw new IllegalStateException("DoH HTTP en " + url + ": " + e.getMessage(), e);
        }
    }

    private static Http.Response request(String url, Map<String, String> headers,
        boolean readBody, int readTimeoutMs, int redirects) throws IOException {
        if (redirects > MAX_REDIRECTS) {
            throw new IOException("demasiadas redirecciones");
        }
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            throw new IOException("URL inválida: " + url);
        }
        String scheme = uri.getScheme();
        String host = uri.getHost();
        if (scheme == null || host == null) {
            throw new IOException("URL sin host: " + url);
        }
        boolean tls = "https".equalsIgnoreCase(scheme);
        int port = uri.getPort() > 0 ? uri.getPort() : (tls ? 443 : 80);
        String ip = resolve(host);
        if (ip == null) {
            throw new IOException("DoH no pudo resolver " + host);
        }

        int timeout = readTimeoutMs > 0 ? readTimeoutMs : Config.READ_TIMEOUT_MS;
        Socket plain = new Socket();
        Socket socket = plain;
        try {
            plain.connect(new InetSocketAddress(ip, port), Config.CONNECT_TIMEOUT_MS);
            plain.setSoTimeout(timeout);
            if (tls) {
                SSLSocketFactory factory = Http.trustAllSsl();
                if (factory == null) {
                    throw new IOException("sin SSLSocketFactory");
                }
                SSLSocket ssl = (SSLSocket) factory.createSocket(plain, host, port, true);
                configureSni(ssl, host);
                ssl.setSoTimeout(timeout);
                ssl.startHandshake();
                socket = ssl;
            }

            String path = uri.getRawPath();
            if (path == null || path.length() == 0) {
                path = "/";
            }
            if (uri.getRawQuery() != null) {
                path += "?" + uri.getRawQuery();
            }
            boolean defaultPort = (tls && port == 443) || (!tls && port == 80);
            StringBuilder req = new StringBuilder();
            req.append("GET ").append(path).append(" HTTP/1.1\r\n");
            req.append("Host: ").append(host).append(defaultPort ? "" : ":" + port).append("\r\n");
            req.append("User-Agent: ").append(Config.USER_AGENT).append("\r\n");
            req.append("Accept: */*\r\n");
            req.append("Accept-Encoding: identity\r\n");
            req.append("Connection: close\r\n");
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    String k = e.getKey();
                    if (k == null || e.getValue() == null
                            || "Host".equalsIgnoreCase(k)
                            || "User-Agent".equalsIgnoreCase(k)
                            || "Connection".equalsIgnoreCase(k)
                            || "Accept-Encoding".equalsIgnoreCase(k)) {
                        continue;
                    }
                    req.append(k).append(": ").append(e.getValue()).append("\r\n");
                }
            }
            req.append("\r\n");

            OutputStream os = socket.getOutputStream();
            os.write(req.toString().getBytes(StandardCharsets.ISO_8859_1));
            os.flush();

            InputStream in = new BufferedInputStream(socket.getInputStream());
            String status = readLine(in);
            if (status == null) {
                throw new IOException("respuesta HTTP vacía");
            }
            String[] statusParts = status.split(" ");
            if (statusParts.length < 2) {
                throw new IOException("status HTTP ilegible: " + status);
            }
            int code;
            try {
                code = Integer.parseInt(statusParts[1]);
            } catch (NumberFormatException e) {
                throw new IOException("status HTTP ilegible: " + status);
            }
            Map<String, String> responseHeaders = new LinkedHashMap<String, String>();
            String line;
            while ((line = readLine(in)) != null && line.length() > 0) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    responseHeaders.put(
                        line.substring(0, colon).trim().toLowerCase(Locale.US),
                        line.substring(colon + 1).trim());
                }
            }

            if (code >= 300 && code < 400 && responseHeaders.get("location") != null) {
                String next = responseHeaders.get("location");
                URI target = uri.resolve(next);
                closeQuietly(socket);
                return request(target.toString(), headers, readBody, readTimeoutMs,
                    redirects + 1);
            }

            byte[] body = readBody ? readFully(in, responseHeaders) : new byte[0];
            String encoding = responseHeaders.get("content-encoding");
            if (body.length > 0 && encoding != null
                    && encoding.toLowerCase(Locale.US).contains("gzip")) {
                body = gunzip(body);
            }
            return new Http.Response(code, headersToString(responseHeaders), body);
        } finally {
            closeQuietly(socket);
        }
    }

    /** Resuelve un host por DoH, con cache positiva/negativa. Devuelve null si falla. */
    private static String resolve(String host) {
        if (isIpLiteral(host)) {
            return host;
        }
        long now = System.currentTimeMillis();
        Entry cached = CACHE.get(host);
        if (cached != null && cached.fresh(now)) {
            return cached.ip;
        }
        String ip = queryDoh("https://1.1.1.1/dns-query?name=", host);
        if (ip == null) {
            ip = queryDoh("https://8.8.8.8/resolve?name=", host);
        }
        if (CACHE.size() > MAX_CACHE) {
            CACHE.clear();
        }
        CACHE.put(host, new Entry(ip, now));
        if (ip != null) {
            System.err.println("[DoH] " + host + " -> " + ip);
        }
        return ip;
    }

    private static String queryDoh(String endpoint, String host) {
        HttpURLConnection conn = null;
        try {
            String url = endpoint + URLEncoder.encode(host, "UTF-8") + "&type=A";
            conn = (HttpURLConnection) new URL(url).openConnection();
            if (conn instanceof HttpsURLConnection) {
                HttpsURLConnection https = (HttpsURLConnection) conn;
                if (Http.trustAllSsl() != null) {
                    https.setSSLSocketFactory(Http.trustAllSsl());
                }
                https.setHostnameVerifier(Http.trustAllHosts());
            }
            conn.setConnectTimeout(Config.CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(Config.READ_TIMEOUT_MS);
            conn.setRequestProperty("Accept", "application/dns-json");
            conn.setRequestProperty("User-Agent", Config.USER_AGENT);
            if (conn.getResponseCode() != 200) {
                return null;
            }
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > 65536) {
                    break;
                }
            }
            in.close();
            String json = new String(out.toByteArray(), StandardCharsets.UTF_8);
            Matcher m = ANSWER_RE.matcher(json);
            return m.find() ? m.group(1) : null;
        } catch (Exception e) {
            return null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    private static byte[] readFully(InputStream in, Map<String, String> headers)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
        String transfer = headers.get("transfer-encoding");
        if (transfer != null && transfer.toLowerCase(Locale.US).contains("chunked")) {
            while (true) {
                String sizeLine = readLine(in);
                if (sizeLine == null) {
                    break;
                }
                int semi = sizeLine.indexOf(';');
                if (semi >= 0) {
                    sizeLine = sizeLine.substring(0, semi);
                }
                int size;
                try {
                    size = Integer.parseInt(sizeLine.trim(), 16);
                } catch (NumberFormatException e) {
                    break;
                }
                if (size == 0) {
                    readLine(in);
                    break;
                }
                copy(in, out, size);
                readLine(in);
                if (out.size() > Config.MAX_BODY_BYTES) {
                    break;
                }
            }
        } else if (headers.get("content-length") != null) {
            try {
                int size = Integer.parseInt(headers.get("content-length").trim());
                copy(in, out, size);
            } catch (NumberFormatException e) {
                copyUntilEof(in, out);
            }
        } else {
            copyUntilEof(in, out);
        }
        return out.toByteArray();
    }

    private static void copy(InputStream in, ByteArrayOutputStream out, int size)
            throws IOException {
        byte[] buf = new byte[16384];
        int left = size;
        while (left > 0) {
            int n = in.read(buf, 0, Math.min(buf.length, left));
            if (n < 0) {
                break;
            }
            out.write(buf, 0, n);
            left -= n;
            if (out.size() > Config.MAX_BODY_BYTES) {
                break;
            }
        }
    }

    private static void copyUntilEof(InputStream in, ByteArrayOutputStream out)
            throws IOException {
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > Config.MAX_BODY_BYTES) {
                break;
            }
        }
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') {
                break;
            }
            if (c != '\r') {
                out.write(c);
            }
        }
        if (c == -1 && out.size() == 0) {
            return null;
        }
        return new String(out.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private static byte[] gunzip(byte[] body) {
        GZIPInputStream gzip = null;
        try {
            gzip = new GZIPInputStream(new ByteArrayInputStream(body));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = gzip.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (out.size() > Config.MAX_BODY_BYTES) {
                    break;
                }
            }
            return out.toByteArray();
        } catch (Exception e) {
            return body;
        } finally {
            if (gzip != null) {
                try {
                    gzip.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static String headersToString(Map<String, String> headers) {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : headers.entrySet()) {
            sb.append(e.getKey()).append(": ").append(e.getValue()).append('\n');
        }
        return sb.toString();
    }

    private static boolean isIpLiteral(String host) {
        if (host == null || host.length() == 0) {
            return false;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if ((c < '0' || c > '9') && c != '.') {
                return false;
            }
        }
        return true;
    }

    /** Configura SNI explícitamente para Android API 21+ (Conscrypt) y JVM. */
    private static void configureSni(SSLSocket ssl, String host) {
        if (host == null || isIpLiteral(host)) {
            return;
        }
        try {
            // Android Conscrypt (API 21+): OpenSSLSocketImpl.setHostname(String)
            java.lang.reflect.Method setHost = ssl.getClass().getMethod("setHostname", String.class);
            setHost.invoke(ssl, host);
        } catch (Exception ignored) {
        }
        try {
            // Java 8+ y Android API 24+: SSLParameters.setServerNames
            javax.net.ssl.SSLParameters params = ssl.getSSLParameters();
            params.setServerNames(java.util.Collections.<javax.net.ssl.SNIServerName>singletonList(
                new javax.net.ssl.SNIHostName(host)));
            ssl.setSSLParameters(params);
        } catch (Throwable ignored) {
            // SNIHostName no existe en Android API 21-23; Conscrypt arriba ya lo fijó.
        }
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }
}
