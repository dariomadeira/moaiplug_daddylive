package com.infomak.moai.daddylive;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.cert.X509Certificate;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/** HTTP mínimo con HttpURLConnection (mismo patrón que moaiplug_telefe). */
final class Http {

    private static final SSLSocketFactory TRUST_ALL_SSL;
    private static final HostnameVerifier TRUST_ALL_HOSTS = new HostnameVerifier() {
        @Override
        public boolean verify(String hostname, SSLSession session) {
            return true;
        }
    };

    static {
        // El CDN exige `Origin`; la JVM de escritorio lo descarta salvo con
        // esta propiedad (Android lo envía siempre). Solo afecta al autotest.
        System.setProperty("sun.net.http.allowRestrictedHeaders", "true");
        SSLSocketFactory sf = null;
        try {
            TrustManager[] trustAll = new TrustManager[] {
                new X509TrustManager() {
                    public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                    public void checkClientTrusted(X509Certificate[] c, String a) {}
                    public void checkServerTrusted(X509Certificate[] c, String a) {}
                }
            };
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, trustAll, new java.security.SecureRandom());
            sf = sc.getSocketFactory();
        } catch (Exception ignored) {
        }
        TRUST_ALL_SSL = sf;
    }

    private Http() {
    }

    /** Fábrica TLS que acepta cualquier certificado (la usan Http y Doh). */
    static SSLSocketFactory trustAllSsl() {
        return TRUST_ALL_SSL;
    }

    /** Verificador que acepta cualquier hostname (solo lo usa el DoH por IP). */
    static HostnameVerifier trustAllHosts() {
        return TRUST_ALL_HOSTS;
    }

    static final class Response {
        final int code;
        final String headers;
        final byte[] body;

        Response(int code, String headers, byte[] body) {
            this.code = code;
            this.headers = headers;
            this.body = body;
        }
    }

    /** GET y devuelve el body completo como String UTF-8. Lanza si no es 2xx. */
    static String get(String url, Map<String, String> headers) {
        Response r = getResponse(url, headers, true);
        if (r.code < 200 || r.code >= 300) {
            throw new IllegalStateException("HTTP " + r.code + " en " + url);
        }
        return new String(r.body, java.nio.charset.StandardCharsets.UTF_8);
    }

    /** GET devolviendo la Response completa (no lanza por código de estado). */
    static Response getResponse(String url, Map<String, String> headers, boolean readBody) {
        return getResponse(url, headers, readBody, Config.READ_TIMEOUT_MS);
    }

    /** Stream HTTP abierto para pipe directo (soporta DNS normal y DoH Keep-Alive). */
    static final class StreamHandle {
        final int code;
        final long contentLength;
        final InputStream in;
        private final HttpURLConnection httpConn;
        private final Doh.StreamResponse dohResp;

        StreamHandle(int code, long contentLength, InputStream in,
            HttpURLConnection httpConn, Doh.StreamResponse dohResp) {
            this.code = code;
            this.contentLength = contentLength;
            this.in = in;
            this.httpConn = httpConn;
            this.dohResp = dohResp;
        }

        void finish(boolean fullyConsumed) {
            if (dohResp != null) {
                dohResp.finish(fullyConsumed);
                return;
            }
            if (in != null) {
                try {
                    in.close();
                } catch (Exception ignored) {
                }
            }
            if (httpConn != null && !fullyConsumed) {
                httpConn.disconnect();
            }
        }
    }

    /** Abre un GET en streaming (sin cargar todo el cuerpo en RAM). */
    static StreamHandle openStream(String url, Map<String, String> headers,
        int readTimeoutMs) throws IOException {
        if (Doh.hasCachedIp(url)) {
            Doh.StreamResponse sr = Doh.openStream(url, headers, readTimeoutMs);
            return new StreamHandle(sr.code, sr.contentLength, sr.bodyStream, null, sr);
        }
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            if (conn instanceof HttpsURLConnection && TRUST_ALL_SSL != null) {
                HttpsURLConnection sconn = (HttpsURLConnection) conn;
                sconn.setSSLSocketFactory(TRUST_ALL_SSL);
                sconn.setHostnameVerifier(TRUST_ALL_HOSTS);
            }
            conn.setConnectTimeout(Config.CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(readTimeoutMs > 0 ? readTimeoutMs : Config.READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", Config.USER_AGENT);
            conn.setRequestProperty("Accept", "*/*");
            conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            conn.connect();
            int code = conn.getResponseCode();
            long len = parseContentLength(conn);
            InputStream in = code >= 200 && code < 300
                ? conn.getInputStream()
                : conn.getErrorStream();
            return new StreamHandle(code, len, in, conn, null);
        } catch (IOException e) {
            if (conn != null) {
                conn.disconnect();
            }
            if (Doh.isDnsFailure(e)) {
                Doh.StreamResponse sr = Doh.openStream(url, headers, readTimeoutMs);
                return new StreamHandle(sr.code, sr.contentLength, sr.bodyStream, null, sr);
            }
            throw e;
        }
    }

    /** Igual que {@link #getResponse(String, Map, boolean)} pero con read timeout propio. */
    static Response getResponse(String url, Map<String, String> headers, boolean readBody,
        int readTimeoutMs) {
        // Si este host ya falló en el DNS del sistema y tiene IP en caché DoH,
        // ir directo por DoH sin volver a esperar otro rechazo del router.
        if (Doh.hasCachedIp(url)) {
            return Doh.getResponse(url, headers, readBody, readTimeoutMs);
        }
        HttpURLConnection conn = null;
        boolean reusable = false;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            if (conn instanceof HttpsURLConnection && TRUST_ALL_SSL != null) {
                HttpsURLConnection sconn = (HttpsURLConnection) conn;
                sconn.setSSLSocketFactory(TRUST_ALL_SSL);
                sconn.setHostnameVerifier(TRUST_ALL_HOSTS);
            }
            conn.setConnectTimeout(Config.CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(readTimeoutMs > 0 ? readTimeoutMs : Config.READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", Config.USER_AGENT);
            conn.setRequestProperty("Accept", "*/*");
            conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9");
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    conn.setRequestProperty(e.getKey(), e.getValue());
                }
            }
            conn.connect();
            int code = conn.getResponseCode();
            byte[] body;
            InputStream in = code >= 200 && code < 300
                ? conn.getInputStream()
                : conn.getErrorStream();
            if (readBody) {
                body = readFully(in);
            } else {
                body = new byte[0];
            }
            Response response = new Response(code, headersToString(conn), body);
            reusable = readBody;
            return response;
        } catch (IOException e) {
            // DNS del router bloqueado (p. ej. "Query refused"): se resuelve
            // por DNS-over-HTTPS y se conecta por IP manteniendo SNI/Host.
            if (Doh.isDnsFailure(e)) {
                try {
                    return Doh.getResponse(url, headers, readBody, readTimeoutMs);
                } catch (RuntimeException dohError) {
                    e.addSuppressed(dohError);
                }
            }
            throw new IllegalStateException("Error HTTP en " + url + ": "
                + e.getMessage(), e);
        } finally {
            // Con el cuerpo leído y cerrado, la conexión vuelve al pool
            // keep-alive: el próximo pedido al mismo host evita otro handshake TLS.
            if (conn != null && !reusable) {
                conn.disconnect();
            }
        }
    }

    private static long parseContentLength(HttpURLConnection conn) {
        String raw = conn.getHeaderField("Content-Length");
        if (raw != null) {
            try {
                return Long.parseLong(raw.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return conn.getContentLength();
    }

    private static String headersToString(HttpURLConnection conn) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; ; i++) {
            String k = conn.getHeaderFieldKey(i);
            String v = conn.getHeaderField(i);
            if (k == null && v == null) {
                break;
            }
            sb.append(k != null ? k + ": " + v : v).append('\n');
        }
        return sb.toString();
    }

    private static byte[] readFully(InputStream in) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
        byte[] buf = new byte[16384];
        int n;
        try {
            while ((n = in.read(buf)) != -1) {
                bos.write(buf, 0, n);
                if (bos.size() > Config.MAX_BODY_BYTES) {
                    break;
                }
            }
        } finally {
            in.close();
        }
        return bos.toByteArray();
    }
}