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
import java.util.ArrayDeque;
import java.util.Deque;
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
 * Cuando [Http] no puede resolver un host (o ya está en caché DoH), esta clase:
 *   1. resuelve el host con DNS-over-HTTPS por IP (1.1.1.1 / 8.8.8.8), sin
 *      depender del DNS del sistema;
 *   2. conecta el socket directamente a la IP y hace TLS con SNI y cabecera
 *      Host del hostname real, reutilizando conexiones HTTP/1.1 Keep-Alive
 *      para evitar handshakes TLS repetidos en cada playlist y segmento;
 *   3. soporta tanto lectura completa ([getResponse]) como streaming directo
 *      ([openStream]) para entregar segmentos MPEG-TS a ExoPlayer sin esperar
 *      la descarga completa en RAM.
 */
final class Doh {

    private static final long TTL_MS = 10L * 60L * 1000L;
    private static final long NEGATIVE_MS = 30L * 1000L;
    private static final long IDLE_CONN_MS = 25L * 1000L;
    private static final int MAX_POOL_PER_HOST = 4;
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

    private static final class PooledConn {
        final Socket socket;
        final BufferedInputStream in;
        final OutputStream os;
        final long returnedAt;

        PooledConn(Socket socket, BufferedInputStream in, OutputStream os, long returnedAt) {
            this.socket = socket;
            this.in = in;
            this.os = os;
            this.returnedAt = returnedAt;
        }
    }

    /** Respuesta abierta para streaming directo (segmentos) con retorno al pool KA. */
    static final class StreamResponse {
        final int code;
        final Map<String, String> headers;
        final long contentLength; // -1 si desconocido / chunked
        final InputStream bodyStream;
        private final String poolKey;
        private final PooledConn conn;
        private final boolean canReuse;
        private boolean closed;

        StreamResponse(int code, Map<String, String> headers, long contentLength,
            InputStream bodyStream, String poolKey, PooledConn conn, boolean canReuse) {
            this.code = code;
            this.headers = headers;
            this.contentLength = contentLength;
            this.bodyStream = bodyStream;
            this.poolKey = poolKey;
            this.conn = conn;
            this.canReuse = canReuse;
        }

        void finish(boolean fullyConsumed) {
            if (closed) {
                return;
            }
            closed = true;
            if (fullyConsumed && canReuse) {
                releaseConn(poolKey, conn);
            } else {
                closeQuietly(conn.socket);
            }
        }
    }

    private static final ConcurrentHashMap<String, Entry> CACHE =
        new ConcurrentHashMap<String, Entry>();
    private static final ConcurrentHashMap<String, Deque<PooledConn>> POOL =
        new ConcurrentHashMap<String, Deque<PooledConn>>();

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

    /** Igual que [Http#getResponse] pero resolviendo por DoH y con Keep-Alive. */
    static Http.Response getResponse(String url, Map<String, String> headers,
        boolean readBody, int readTimeoutMs) {
        try {
            return request(url, headers, readBody, readTimeoutMs, 0);
        } catch (IOException e) {
            throw new IllegalStateException("DoH HTTP en " + url + ": " + e.getMessage(), e);
        }
    }

    /**
     * Abre una respuesta HTTP en streaming (sin cargar todo el cuerpo en RAM).
     * El llamador DEBE invocar {@link StreamResponse#finish(boolean)} al terminar.
     */
    static StreamResponse openStream(String url, Map<String, String> headers,
        int readTimeoutMs) throws IOException {
        return openStreamInternal(url, headers, readTimeoutMs, 0);
    }

    private static Http.Response request(String url, Map<String, String> headers,
        boolean readBody, int readTimeoutMs, int redirects) throws IOException {
        StreamResponse sr = openStreamInternal(url, headers, readTimeoutMs, redirects);
        boolean fullyRead = false;
        try {
            byte[] body;
            if (readBody) {
                body = drainStream(sr.bodyStream, Config.MAX_BODY_BYTES);
                fullyRead = body.length <= Config.MAX_BODY_BYTES;
            } else {
                body = new byte[0];
                fullyRead = (sr.contentLength == 0);
            }
            String encoding = sr.headers.get("content-encoding");
            if (body.length > 0 && encoding != null
                    && encoding.toLowerCase(Locale.US).contains("gzip")) {
                body = gunzip(body);
            }
            return new Http.Response(sr.code, headersToString(sr.headers), body);
        } finally {
            sr.finish(fullyRead);
        }
    }

    private static StreamResponse openStreamInternal(String url, Map<String, String> headers,
        int readTimeoutMs, int redirects) throws IOException {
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
        String poolKey = (tls ? "https://" : "http://") + host + ":" + port;
        byte[] reqBytes = buildRequest(uri, host, port, tls, headers);

        // Si reusamos una conexión del pool y el servidor la cerró en idle,
        // reintentamos una vez con conexión nueva.
        for (int attempt = 0; attempt < 2; attempt++) {
            PooledConn conn = (attempt == 0) ? borrowConn(poolKey, timeout) : null;
            boolean reused = (conn != null);
            if (conn == null) {
                conn = openConn(ip, host, port, tls, timeout);
            }
            try {
                conn.os.write(reqBytes);
                conn.os.flush();

                String status = readLine(conn.in);
                if (status == null) {
                    closeQuietly(conn.socket);
                    if (reused) {
                        continue;
                    }
                    throw new IOException("respuesta HTTP vacía");
                }
                String[] statusParts = status.split(" ");
                if (statusParts.length < 2) {
                    closeQuietly(conn.socket);
                    throw new IOException("status HTTP ilegible: " + status);
                }
                int code;
                try {
                    code = Integer.parseInt(statusParts[1]);
                } catch (NumberFormatException e) {
                    closeQuietly(conn.socket);
                    throw new IOException("status HTTP ilegible: " + status);
                }
                Map<String, String> responseHeaders = new LinkedHashMap<String, String>();
                String line;
                while ((line = readLine(conn.in)) != null && line.length() > 0) {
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
                    closeQuietly(conn.socket);
                    return openStreamInternal(target.toString(), headers, readTimeoutMs,
                        redirects + 1);
                }

                String connHdr = responseHeaders.get("connection");
                boolean serverClose = connHdr != null
                    && connHdr.toLowerCase(Locale.US).contains("close");
                String transfer = responseHeaders.get("transfer-encoding");
                boolean chunked = transfer != null
                    && transfer.toLowerCase(Locale.US).contains("chunked");
                long contentLen = -1L;
                if (!chunked && responseHeaders.get("content-length") != null) {
                    try {
                        contentLen = Long.parseLong(responseHeaders.get("content-length").trim());
                    } catch (NumberFormatException ignored) {
                    }
                }

                InputStream bodyIn;
                boolean canReuse;
                if (chunked) {
                    bodyIn = new ChunkedInputStream(conn.in);
                    canReuse = !serverClose;
                } else if (contentLen >= 0) {
                    bodyIn = new FixedLengthInputStream(conn.in, contentLen);
                    canReuse = !serverClose;
                } else {
                    bodyIn = conn.in;
                    canReuse = false;
                }
                return new StreamResponse(code, responseHeaders, contentLen, bodyIn,
                    poolKey, conn, canReuse);
            } catch (IOException e) {
                closeQuietly(conn.socket);
                if (reused) {
                    continue;
                }
                throw e;
            }
        }
        throw new IOException("no se pudo conectar a " + host);
    }

    private static byte[] buildRequest(URI uri, String host, int port, boolean tls,
        Map<String, String> headers) {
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
        req.append("Accept-Encoding: gzip\r\n");
        req.append("Connection: keep-alive\r\n");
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
        return req.toString().getBytes(StandardCharsets.ISO_8859_1);
    }

    private static PooledConn openConn(String ip, String host, int port, boolean tls,
        int timeout) throws IOException {
        Socket plain = new Socket();
        Socket socket = plain;
        try {
            plain.setTcpNoDelay(true);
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
            return new PooledConn(socket, new BufferedInputStream(socket.getInputStream(), 32768),
                socket.getOutputStream(), System.currentTimeMillis());
        } catch (IOException e) {
            closeQuietly(socket);
            throw e;
        }
    }

    private static PooledConn borrowConn(String key, int timeout) {
        Deque<PooledConn> q = POOL.get(key);
        if (q == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        synchronized (q) {
            while (!q.isEmpty()) {
                PooledConn c = q.pollLast();
                if (c == null) {
                    break;
                }
                if (c.socket.isClosed() || !c.socket.isConnected()
                        || now - c.returnedAt > IDLE_CONN_MS) {
                    closeQuietly(c.socket);
                    continue;
                }
                try {
                    c.socket.setSoTimeout(timeout);
                    return c;
                } catch (Exception e) {
                    closeQuietly(c.socket);
                }
            }
        }
        return null;
    }

    private static void releaseConn(String key, PooledConn c) {
        if (c == null || c.socket.isClosed()) {
            return;
        }
        Deque<PooledConn> q = POOL.get(key);
        if (q == null) {
            Deque<PooledConn> fresh = new ArrayDeque<PooledConn>();
            Deque<PooledConn> prev = POOL.putIfAbsent(key, fresh);
            q = prev != null ? prev : fresh;
        }
        PooledConn updated = new PooledConn(c.socket, c.in, c.os, System.currentTimeMillis());
        synchronized (q) {
            while (q.size() >= MAX_POOL_PER_HOST) {
                PooledConn old = q.pollFirst();
                if (old != null) {
                    closeQuietly(old.socket);
                }
            }
            q.offerLast(updated);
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

    private static byte[] drainStream(InputStream in, int maxBytes) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(16384);
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) {
            out.write(buf, 0, n);
            if (out.size() > maxBytes) {
                break;
            }
        }
        return out.toByteArray();
    }

    private static final class FixedLengthInputStream extends InputStream {
        private final InputStream in;
        private long remaining;

        FixedLengthInputStream(InputStream in, long length) {
            this.in = in;
            this.remaining = length;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int b = in.read();
            if (b >= 0) {
                remaining--;
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int toRead = (int) Math.min(len, remaining);
            int n = in.read(b, off, toRead);
            if (n > 0) {
                remaining -= n;
            }
            return n;
        }
    }

    private static final class ChunkedInputStream extends InputStream {
        private final InputStream in;
        private int chunkRemaining = 0;
        private boolean eof = false;

        ChunkedInputStream(InputStream in) {
            this.in = in;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int n = read(one, 0, 1);
            return n <= 0 ? -1 : (one[0] & 0xFF);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (eof) {
                return -1;
            }
            while (chunkRemaining == 0) {
                String sizeLine = readLine(in);
                if (sizeLine == null) {
                    eof = true;
                    return -1;
                }
                int semi = sizeLine.indexOf(';');
                if (semi >= 0) {
                    sizeLine = sizeLine.substring(0, semi);
                }
                String trimmed = sizeLine.trim();
                if (trimmed.length() == 0) {
                    continue;
                }
                try {
                    chunkRemaining = Integer.parseInt(trimmed, 16);
                } catch (NumberFormatException e) {
                    eof = true;
                    return -1;
                }
                if (chunkRemaining == 0) {
                    // Drenar posibles trailers hasta la línea vacía final.
                    String trailer;
                    while ((trailer = readLine(in)) != null && trailer.length() > 0) {
                    }
                    eof = true;
                    return -1;
                }
            }
            int toRead = Math.min(len, chunkRemaining);
            int n = in.read(b, off, toRead);
            if (n < 0) {
                eof = true;
                return -1;
            }
            chunkRemaining -= n;
            if (chunkRemaining == 0) {
                readLine(in); // CRLF tras el chunk
            }
            return n;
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

    /** Configura SNI explícitamente para JVM / Android API 24+ y fallback API 21-23. */
    private static void configureSni(SSLSocket ssl, String host) {
        if (host == null || isIpLiteral(host)) {
            return;
        }
        try {
            javax.net.ssl.SSLParameters params = ssl.getSSLParameters();
            params.setServerNames(java.util.Collections.<javax.net.ssl.SNIServerName>singletonList(
                new javax.net.ssl.SNIHostName(host)));
            ssl.setSSLParameters(params);
            return;
        } catch (Throwable ignored) {
            // SNIHostName no existe en Android API 21-23: fallback a Conscrypt.
        }
        try {
            java.lang.reflect.Method setHost = ssl.getClass().getMethod("setHostname", String.class);
            setHost.invoke(ssl, host);
        } catch (Exception ignored) {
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
