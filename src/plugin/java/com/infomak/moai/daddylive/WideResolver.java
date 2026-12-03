package com.infomak.moai.daddylive;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Respaldo para canales sin stream en `cast`: el player `/player/stream-{id}.php`
 * de DaddyLive embebe `wideiptv.top/daddy.php?stream=SLUG` ->
 * `wideiptv.top/player/SLUG` -> `streamUrl: "https://cdn.hdm1.net/.../index.m3u8?token=..."`.
 *
 * El token dura ~5 min; cacheamos la fuente por 4 min y al vencer se vuelve a
 * pedir `/player/SLUG` (sin tener que descargar de nuevo los 680 KB de DaddyLive).
 */
final class WideResolver {

    static final class Source {
        final String playlistUrl;
        final String referer;
        final String playerPageUrl;
        final long expiresAtMs;

        Source(String playlistUrl, String referer, String playerPageUrl, long expiresAtMs) {
            this.playlistUrl = playlistUrl;
            this.referer = referer;
            this.playerPageUrl = playerPageUrl;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static final Pattern IFRAME_RE = Pattern.compile(
        "<iframe[^>]+src\\s*=\\s*[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE);
    private static final Pattern STREAM_URL_RE = Pattern.compile(
        "streamUrl\\s*:\\s*[\"']([^\"']+\\.m3u8[^\"']*)[\"']");
    private static final Pattern EXPIRES_IN_RE = Pattern.compile(
        "tokenExpiresIn\\s*:\\s*(\\d+)");

    private static final ConcurrentHashMap<String, Source> SOURCES =
        new ConcurrentHashMap<String, Source>();
    /** Página interna `wideiptv.top/player/SLUG` por canal para refrescos rápidos. */
    private static final ConcurrentHashMap<String, String> PLAYER_PAGES =
        new ConcurrentHashMap<String, String>();
    /** Canales que no tienen player wideiptv: no reintentar cada segundo. */
    private static final ConcurrentHashMap<String, Long> NEGATIVE =
        new ConcurrentHashMap<String, Long>();

    private static final long NEGATIVE_TTL_MS = 5L * 60L * 1000L;

    private WideResolver() {
    }

    static Source cached(String channelId) {
        Source s = SOURCES.get(channelId);
        if (s == null) {
            return null;
        }
        if (System.currentTimeMillis() >= s.expiresAtMs) {
            SOURCES.remove(channelId, s);
            return null;
        }
        return s;
    }

    static void invalidate(String channelId) {
        SOURCES.remove(channelId);
    }

    static Source resolve(String channelId, long deadline) {
        long now = System.currentTimeMillis();
        if (now >= deadline - 1200L) {
            return null;
        }
        Long negUntil = NEGATIVE.get(channelId);
        if (negUntil != null && now < negUntil) {
            return null;
        }

        // Si ya conocemos la URL interna `/player/SLUG`, refrescamos el token directo.
        String knownPlayer = PLAYER_PAGES.get(channelId);
        if (knownPlayer != null) {
            Source refreshed = fromPlayerPage(knownPlayer, originOf(knownPlayer) + "/", deadline);
            if (refreshed != null) {
                SOURCES.put(channelId, refreshed);
                return refreshed;
            }
            PLAYER_PAGES.remove(channelId);
        }

        String base = Config.DLHD_BASES[0];
        String pageUrl = base + "/player/stream-" + channelId + ".php";
        try {
            Http.Response page = Http.getResponse(pageUrl, htmlHeaders(base + "/"), true,
                timeoutFor(deadline));
            if (page.code != 200 || page.body == null || page.body.length == 0) {
                return null;
            }
            String html = new String(page.body, StandardCharsets.UTF_8);
            Matcher im = IFRAME_RE.matcher(html);
            if (!im.find()) {
                NEGATIVE.put(channelId, System.currentTimeMillis() + NEGATIVE_TTL_MS);
                return null;
            }
            String embed = resolveUrl(pageUrl, im.group(1));
            if (embed == null || !embed.contains("wideiptv")) {
                NEGATIVE.put(channelId, System.currentTimeMillis() + NEGATIVE_TTL_MS);
                return null;
            }
            if (System.currentTimeMillis() >= deadline - 1000L) {
                return null;
            }

            Http.Response er = Http.getResponse(embed, htmlHeaders(pageUrl), true,
                timeoutFor(deadline));
            if (er.code != 200 || er.body == null || er.body.length == 0) {
                return null;
            }
            String ehtml = new String(er.body, StandardCharsets.UTF_8);
            Matcher im2 = IFRAME_RE.matcher(ehtml);
            String playerUrl = im2.find() ? resolveUrl(embed, im2.group(1)) : embed;
            if (playerUrl == null) {
                return null;
            }

            Source s = fromPlayerPage(playerUrl, embed, deadline);
            if (s != null) {
                PLAYER_PAGES.put(channelId, playerUrl);
                SOURCES.put(channelId, s);
                NEGATIVE.remove(channelId);
                System.err.println("[Wide] canal " + channelId + " -> " + hostOf(s.playlistUrl));
                return s;
            }
        } catch (Exception e) {
            System.err.println("[Wide] canal " + channelId + " fallo: " + e.getMessage());
        }
        return null;
    }

    private static Source fromPlayerPage(String playerUrl, String referer, long deadline) {
        if (System.currentTimeMillis() >= deadline - 800L) {
            return null;
        }
        try {
            Http.Response pr = Http.getResponse(playerUrl, htmlHeaders(referer), true,
                timeoutFor(deadline));
            if (pr.code != 200 || pr.body == null || pr.body.length == 0) {
                return null;
            }
            String phtml = new String(pr.body, StandardCharsets.UTF_8);
            Matcher sm = STREAM_URL_RE.matcher(phtml);
            if (!sm.find()) {
                return null;
            }
            String streamUrl = sm.group(1).replace("\\/", "/");
            long ttlMs = 240L * 1000L; // 4 min por defecto
            Matcher em = EXPIRES_IN_RE.matcher(phtml);
            if (em.find()) {
                try {
                    long sec = Long.parseLong(em.group(1));
                    if (sec > 60) {
                        ttlMs = (sec - 45L) * 1000L;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            return new Source(streamUrl, playerUrl, playerUrl, System.currentTimeMillis() + ttlMs);
        } catch (Exception e) {
            return null;
        }
    }

    private static Map<String, String> htmlHeaders(String referer) {
        Map<String, String> h = new LinkedHashMap<String, String>();
        h.put("User-Agent", Config.USER_AGENT);
        h.put("Accept", "text/html,application/xhtml+xml");
        if (referer != null) {
            h.put("Referer", referer);
        }
        return h;
    }

    private static int timeoutFor(long deadline) {
        long left = deadline - System.currentTimeMillis();
        if (left < 2000L) {
            return 2000;
        }
        return (int) Math.min((long) Config.PAGE_TIMEOUT_MS, left);
    }

    private static String resolveUrl(String base, String ref) {
        try {
            return URI.create(base).resolve(ref).toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static String originOf(String url) {
        try {
            URI u = URI.create(url);
            return u.getScheme() + "://" + u.getHost();
        } catch (Exception e) {
            return "https://wideiptv.top";
        }
    }

    private static String hostOf(String url) {
        try {
            return URI.create(url).getHost();
        } catch (Exception e) {
            return url;
        }
    }
}
