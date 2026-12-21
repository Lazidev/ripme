package com.rarchives.ripme.ripper.rippers;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import com.rarchives.ripme.ripper.AbstractHTMLRipper;
import com.rarchives.ripme.ui.RipStatusMessage.STATUS;
import com.rarchives.ripme.utils.FirefoxCookieUtils;
import com.rarchives.ripme.utils.Http;
import com.rarchives.ripme.utils.RipUtils;
import com.rarchives.ripme.utils.Utils;

/**
 * Rips preview videos from abdl.st model, tag, video, videos, and recommended pages.
 * <p>
 * The site embeds short preview MP4s on {@code img.abdl.st}. Full-length files are hosted on
 * Keep2Share and the page only reveals that link after a per-video Cloudflare Turnstile check,
 * so this ripper downloads the preview files the HTML already publishes and follows
 * {@code rel=next} pagination.
 * <p>
 * abdl.st is behind Cloudflare. Set {@code cookies.abdl.st} (a {@code cf_clearance} cookie) and
 * {@code abdl.useragent} to the browser that solved the challenge, or leave
 * {@code abdl.firefox.cookies=true} to read them from a local Firefox profile.
 */
public class AbdlStRipper extends AbstractHTMLRipper {

    private static final Logger logger = LogManager.getLogger(AbdlStRipper.class);

    private static final String DOMAIN = "abdl.st";
    private static final String ORIGIN = "https://abdl.st/";
    private static final Pattern SUPPORTED_PATH = Pattern.compile(
            "^/(?:model|video|tag)/([^/?#]+)/?$|^/(videos|recommended)/?$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PREVIEW_URL = Pattern.compile(
            "https://img\\.abdl\\.st/static/\\d+/[^\\s\"'<>\\\\?#]+-preview\\.mp4");
    private static final Pattern PREVIEW_FILE = Pattern.compile(
            "\"previewVideo\"\\s*:\\s*\"([^\"]+-preview\\.mp4)\"");
    private static final Pattern OBJECT_ID = Pattern.compile("\"id\"\\s*:\\s*(\\d+)");
    private static final Pattern SORT_PARAM = Pattern.compile("(?:^|&)sort=([^&]+)");
    private static final List<String> FIREFOX_HOSTS = List.of("%abdl.st");

    private static final String CLOUDFLARE_HELP = "abdl.st is behind Cloudflare. "
            + "Set cookies.abdl.st to a cf_clearance cookie from a browser that can open the page, "
            + "and set abdl.useragent to that browser's user agent. "
            + "RipMe also reads abdl.st cookies from Firefox when abdl.firefox.cookies is true.";

    private final Map<String, String> cookies = new java.util.LinkedHashMap<>();
    private String userAgent = USER_AGENT;
    private volatile boolean cookiesLoaded;

    public AbdlStRipper(URL url) throws IOException {
        super(url);
    }

    @Override
    public String getHost() {
        return "abdlst";
    }

    @Override
    protected String getDomain() {
        return DOMAIN;
    }

    @Override
    public boolean canRip(URL url) {
        if (!isSiteHost(url)) {
            return false;
        }
        try {
            getGID(url);
            return true;
        } catch (MalformedURLException e) {
            return false;
        }
    }

    @Override
    public URL sanitizeURL(URL url) throws MalformedURLException, URISyntaxException {
        URI uri = url.toURI();
        String host = uri.getHost() == null ? DOMAIN : stripWww(uri.getHost());
        URI cleaned = new URI("https", uri.getUserInfo(), host, uri.getPort(), uri.getPath(), uri.getQuery(), null);
        return cleaned.toURL();
    }

    @Override
    public String getGID(URL url) throws MalformedURLException {
        if (!isSiteHost(url)) {
            throw new MalformedURLException("Expected an abdl.st URL, got " + url);
        }
        String path = url.getPath() == null ? "" : url.getPath();
        if (path.length() > 1 && path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        Matcher matcher = SUPPORTED_PATH.matcher(path);
        if (!matcher.matches()) {
            throw new MalformedURLException(
                    "Expected an abdl.st model, video, tag, videos, or recommended URL, got " + url);
        }
        String slug = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
        boolean hadSlash = slug.indexOf('/') >= 0 || slug.toLowerCase(Locale.ROOT).contains("%2f");
        slug = URLDecoder.decode(slug, StandardCharsets.UTF_8).replace("/", "-");
        if (hadSlash) {
            slug = slug.replaceAll("-{2,}", "-");
        }
        if ("videos".equalsIgnoreCase(slug) && url.getQuery() != null) {
            Matcher sort = SORT_PARAM.matcher(url.getQuery());
            if (sort.find()) {
                String sortValue = URLDecoder.decode(sort.group(1), StandardCharsets.UTF_8)
                        .replaceAll("[^A-Za-z0-9_-]", "");
                if (!sortValue.isEmpty()) {
                    slug = slug + "_" + sortValue;
                }
            }
        }
        return slug;
    }

    @Override
    public Document getFirstPage() throws IOException {
        loadCookies();
        if (!cookies.containsKey("cf_clearance")) {
            sendUpdate(STATUS.DOWNLOAD_WARN, CLOUDFLARE_HELP);
        }
        return fetchPage(this.url.toExternalForm());
    }

    @Override
    public Document getNextPage(Document page) throws IOException {
        String next = nextPageUrl(page);
        if (next == null || next.isBlank()) {
            return null;
        }
        return fetchPage(next);
    }

    /**
     * @return absolute URL of the next listing page, or null when this page is the last
     */
    public static String nextPageUrl(Document page) {
        if (page == null) {
            return null;
        }
        Element next = page.selectFirst("link[rel=next]");
        if (next == null) {
            return null;
        }
        String href = next.absUrl("href");
        if (href == null || href.isBlank()) {
            href = next.attr("href");
        }
        if (href == null || href.isBlank()) {
            return null;
        }
        return href;
    }

    @Override
    public List<String> getURLsFromPage(Document page) {
        return extractPreviewUrls(page == null ? "" : page.outerHtml());
    }

    public static List<String> extractPreviewUrls(String html) {
        LinkedHashSet<String> urls = new LinkedHashSet<>();
        if (html == null || html.isEmpty()) {
            return new ArrayList<>();
        }
        String normalized = html.replace("\\\"", "\"").replace("&amp;", "&");
        Matcher direct = PREVIEW_URL.matcher(normalized);
        while (direct.find()) {
            urls.add(direct.group());
        }
        Matcher files = PREVIEW_FILE.matcher(normalized);
        while (files.find()) {
            int windowStart = Math.max(0, files.start() - 4000);
            Matcher ids = OBJECT_ID.matcher(normalized.substring(windowStart, files.start()));
            String id = null;
            while (ids.find()) {
                id = ids.group(1);
            }
            if (id != null) {
                urls.add("https://img.abdl.st/static/" + id + "/" + files.group(1));
            }
        }
        return new ArrayList<>(urls);
    }

    @Override
    protected void downloadURL(URL url, int index) {
        loadCookies();
        addURLToDownload(url, getPrefix(index), "", ORIGIN, cookies);
    }

    @Override
    protected String getDownloadUserAgent(URL url) {
        loadCookies();
        return userAgent;
    }

    private Document fetchPage(String pageUrl) throws IOException {
        loadCookies();
        org.jsoup.Connection.Response response = Http.url(pageUrl)
                .userAgent(userAgent)
                .referrer(ORIGIN)
                .cookies(cookies)
                .ignoreHttpErrors()
                .response();
        int status = response.statusCode();
        String body = response.body();
        List<String> previews = extractPreviewUrls(body);
        boolean challenge = looksLikeCloudflareChallenge(body);
        if (status == 401 || status == 403 || status == 503
                || (previews.isEmpty() && challenge)) {
            throw new IOException(CLOUDFLARE_HELP + " (HTTP " + status + " for " + pageUrl + ")");
        }
        if (status >= 400) {
            throw new IOException("HTTP " + status + " fetching " + pageUrl);
        }
        return Jsoup.parse(body, pageUrl);
    }

    private static boolean looksLikeCloudflareChallenge(String body) {
        if (body == null || body.isEmpty()) {
            return false;
        }
        String lower = body.toLowerCase(Locale.ROOT);
        return lower.contains("challenges.cloudflare.com")
                || lower.contains("cf-challenge")
                || lower.contains("just a moment");
    }

    private void loadCookies() {
        if (cookiesLoaded) {
            return;
        }
        cookiesLoaded = true;
        String configuredUa = Utils.getConfigString("abdl.useragent", "");
        Path firefoxProfile = null;
        if (Utils.getConfigBoolean("abdl.firefox.cookies", true)) {
            firefoxProfile = loadFirefoxCookies();
        }
        mergeConfigCookies("cookies.abdl.st");
        mergeConfigCookies("cookies.img.abdl.st");
        if (configuredUa != null && !configuredUa.isBlank()) {
            userAgent = configuredUa.trim();
        } else if (cookies.containsKey("cf_clearance") && firefoxProfile != null) {
            String detected = firefoxUserAgent(firefoxProfile);
            userAgent = detected != null ? detected : FIREFOX_USER_AGENT;
            logger.info("Using Firefox user agent for abdl.st Cloudflare clearance");
        } else {
            userAgent = USER_AGENT;
        }
    }

    private Path loadFirefoxCookies() {
        if (!FirefoxCookieUtils.isSQLiteDriverAvailable()) {
            logger.debug("SQLite JDBC driver not available; skipping Firefox cookies for abdl.st");
            return null;
        }
        Path chosen = null;
        for (Path profile : FirefoxCookieUtils.discoverFirefoxProfiles()) {
            Map<String, String> found = FirefoxCookieUtils.readCookiesFromProfile(profile, FIREFOX_HOSTS);
            if (found.isEmpty()) {
                continue;
            }
            cookies.putAll(found);
            chosen = profile;
            if (found.containsKey("cf_clearance")) {
                logger.info("Loaded abdl.st Cloudflare cookie from Firefox profile {}", profile.getFileName());
                return profile;
            }
        }
        return chosen;
    }

    private void mergeConfigCookies(String key) {
        String raw = Utils.getConfigString(key, "");
        if (raw == null || raw.isBlank()) {
            return;
        }
        Map<String, String> parsed = RipUtils.getCookiesFromString(raw.trim());
        if (!parsed.isEmpty()) {
            cookies.putAll(parsed);
            logger.info("Merged {} cookie(s) from {}", parsed.size(), key);
        }
    }

    public static String firefoxUserAgent(Path profile) {
        Path ini = profile.resolve("compatibility.ini");
        if (!Files.isRegularFile(ini)) {
            return null;
        }
        try {
            for (String line : Files.readAllLines(ini, StandardCharsets.UTF_8)) {
                if (!line.startsWith("LastVersion=")) {
                    continue;
                }
                String version = line.substring("LastVersion=".length()).trim();
                int cut = version.indexOf('_');
                if (cut > 0) {
                    version = version.substring(0, cut);
                }
                if (!version.matches("\\d+(?:\\.\\d+){1,2}")) {
                    return null;
                }
                String[] parts = version.split("\\.");
                String rv = parts.length >= 2 ? parts[0] + "." + parts[1] : version;
                return "Mozilla/5.0 (" + firefoxPlatform() + "; rv:" + rv + ") Gecko/20100101 Firefox/" + rv;
            }
        } catch (IOException e) {
            logger.debug("Could not read Firefox compatibility.ini at {}", ini, e);
        }
        return null;
    }

    private static String firefoxPlatform() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            return "Windows NT 10.0; Win64; x64";
        }
        if (os.contains("mac")) {
            return "Macintosh; Intel Mac OS X 10.15";
        }
        return "X11; Linux x86_64";
    }

    private static boolean isSiteHost(URL url) {
        if (url == null || url.getHost() == null) {
            return false;
        }
        return DOMAIN.equals(stripWww(url.getHost()));
    }

    private static String stripWww(String host) {
        String normalized = host.toLowerCase(Locale.ROOT);
        if (normalized.startsWith("www.")) {
            return normalized.substring(4);
        }
        return normalized;
    }
}
