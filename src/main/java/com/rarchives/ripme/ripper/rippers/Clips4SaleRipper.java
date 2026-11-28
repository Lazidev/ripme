package com.rarchives.ripme.ripper.rippers;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.jsoup.Connection.Response;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import com.rarchives.ripme.ripper.AbstractHTMLRipper;
import com.rarchives.ripme.utils.FirefoxCookieUtils;
import com.rarchives.ripme.utils.Http;
import com.rarchives.ripme.utils.Utils;

/**
 * Ripper for clips4sale.com studio listings and individual clips (NSFW).
 *
 * <p>The studio page is a Remix app. Clip records, including the public preview MP4, are embedded
 * in {@code window.__remixContext}. Further pages use the same studio path with {@code PageN}.
 * A clip permalink redirects onto {@code /studio/{studioId}/{clipId}/{slug}} and exposes one clip.
 *
 * <p>What is downloaded is that preview. The full file is a paid download and is not requested.
 */
public class Clips4SaleRipper extends AbstractHTMLRipper {

    private static final Logger logger = LogManager.getLogger(Clips4SaleRipper.class);

    private static final String REMIX_MARKER = "window.__remixContext = ";
    private static final String ORIGIN = "https://www.clips4sale.com";
    private static final String DEFAULT_CATEGORY = "Cat0-AllCategories";
    private static final String DEFAULT_DISPLAY = "Limit24";
    private static final int MAX_PAGES = 500;
    private static final int PAGE_DELAY_MS = 400;

    private static final List<String> FIREFOX_HOST_PATTERNS = List.of("%clips4sale.com");

    private final Target target;
    private final Set<String> seenClipIds = new LinkedHashSet<>();
    private final Map<String, String> fileNames = new LinkedHashMap<>();
    private final Map<String, String> browserCookies = new LinkedHashMap<>();

    private boolean cookiesLoaded;
    private String origin = ORIGIN;
    private String studioId;
    private String studioSlug;
    private String category;
    private String sortSegment;
    private String display;
    private String keyword;
    /** Absolute URL of the following listing page, or null when this page is the last. */
    private String nextListingUrl;

    public Clips4SaleRipper(URL url) throws IOException {
        super(url);
        target = parse(url);
    }

    @Override
    public String getHost() {
        return "clips4sale";
    }

    @Override
    public String getDomain() {
        return "clips4sale.com";
    }

    @Override
    public boolean canRip(URL url) {
        try {
            parse(url);
            return true;
        } catch (MalformedURLException e) {
            return false;
        }
    }

    @Override
    public String getGID(URL url) throws MalformedURLException {
        Target parsed = parse(url);
        if (parsed.clip) {
            return parsed.clipId;
        }
        return parsed.studioId + "_" + parsed.slug;
    }

    @Override
    public String getAlbumTitle(URL url) throws MalformedURLException {
        Target parsed = parse(url);
        if (parsed.clip) {
            return getHost() + "_" + parsed.clipId;
        }
        return getHost() + "_" + parsed.studioId + "_" + parsed.slug;
    }

    @Override
    public Document getFirstPage() throws IOException {
        loadCookies();
        return fetchDocument(url.toExternalForm());
    }

    @Override
    public Document getNextPage(Document doc) throws IOException {
        if (target.clip || nextListingUrl == null) {
            throw new IOException("No next page found.");
        }
        String pageUrl = nextListingUrl;
        nextListingUrl = null;
        Utils.sleep(PAGE_DELAY_MS);
        logger.info("Loading Clips4Sale page {}", pageUrl);
        return fetchDocument(pageUrl);
    }

    @Override
    public List<String> getURLsFromPage(Document doc) {
        nextListingUrl = null;
        rememberOrigin(doc);
        JSONObject context = remixContext(doc);
        if (context == null) {
            logger.error("Clips4Sale page has no remix data at {}", doc.baseUri());
            return List.of();
        }

        List<String> urls = new ArrayList<>();
        try {
            JSONObject loader = context.getJSONObject("state").getJSONObject("loaderData");
            for (String key : loader.keySet()) {
                if (!(loader.get(key) instanceof JSONObject)) {
                    continue;
                }
                JSONObject node = loader.getJSONObject(key);
                if (target.clip && node.has("clip") && node.get("clip") instanceof JSONObject) {
                    addClip(node.getJSONObject("clip"), urls);
                } else if (!target.clip && node.has("clips")) {
                    rememberListing(node);
                    addClips(node.optJSONArray("clips"), urls);
                    addClips(node.optJSONArray("onSaleClips"), urls);
                    if (!urls.isEmpty()) {
                        int page = node.optInt("page", 1);
                        if (page < MAX_PAGES) {
                            nextListingUrl = listingPageUrl(page + 1);
                        }
                    }
                }
            }
        } catch (JSONException e) {
            logger.error("Failed to read Clips4Sale remix data", e);
        }
        return urls;
    }

    /** File name, without extension, for one clip preview. */
    public String fileNameFor(String clipId, String title) {
        String safe = Utils.filesystemSafe(title == null ? "" : title);
        if (safe.isEmpty()) {
            return clipId;
        }
        return clipId + "_" + safe;
    }

    /** Listing URL for a page number, after a studio page has been parsed. Package use is the tests. */
    public String listingPageUrl(int page) {
        if (studioId == null || studioSlug == null || category == null || sortSegment == null || display == null) {
            return null;
        }
        String url = origin + "/studio/" + studioId + "/" + studioSlug + "/" + category
                + "/Page" + page + "/" + sortSegment + "/" + display;
        if (keyword != null && !keyword.isEmpty()) {
            url += "/search/" + keyword.replace(" ", "%20");
        }
        return url;
    }

    @Override
    protected void downloadURL(URL url, int index) {
        String name = fileNames.getOrDefault(url.toExternalForm(), "clip");
        Map<String, String> cookies = browserCookies.isEmpty() ? null : browserCookies;
        addURLToDownload(url, getPrefix(index), "", origin + "/", cookies, name, "mp4");
    }

    private void addClips(JSONArray clips, List<String> urls) {
        if (clips == null) {
            return;
        }
        for (int i = 0; i < clips.length(); i++) {
            if (clips.get(i) instanceof JSONObject) {
                addClip(clips.getJSONObject(i), urls);
            }
        }
    }

    private void addClip(JSONObject clip, List<String> urls) {
        String clipId = text(clip, "clipId");
        if (clipId.isEmpty()) {
            clipId = text(clip, "id");
        }
        if (clipId.isEmpty() || !seenClipIds.add(clipId)) {
            return;
        }
        String preview = text(clip, "customPreviewUrl");
        if (!isPreviewMp4(preview)) {
            preview = text(clip, "cdn_preview_link");
        }
        if (!isPreviewMp4(preview)) {
            logger.info("Clip {} has no preview mp4", clipId);
            return;
        }
        fileNames.put(preview, fileNameFor(clipId, text(clip, "title")));
        urls.add(preview);
    }

    private void rememberListing(JSONObject node) {
        if (studioId == null && node.has("studioId") && !node.isNull("studioId")) {
            studioId = String.valueOf(node.get("studioId"));
        }
        if (studioSlug == null) {
            String slug = text(node, "studioSlug");
            if (!slug.isEmpty()) {
                studioSlug = slug;
            }
        }
        if (studioId == null) {
            studioId = target.studioId;
        }
        if (studioSlug == null) {
            studioSlug = target.slug;
        }
        if (category == null) {
            category = target.category != null ? target.category : DEFAULT_CATEGORY;
        }
        if (display == null) {
            if (target.display != null) {
                display = target.display;
            } else {
                JSONObject pagination = node.optJSONObject("canonicalPagination");
                String fromPage = pagination == null ? "" : text(pagination, "display");
                display = fromPage.isEmpty() ? DEFAULT_DISPLAY : fromPage;
            }
        }
        if (sortSegment == null) {
            if (target.sort != null) {
                sortSegment = target.sort;
            } else {
                String clipsSort = text(node, "clipsSort");
                if (clipsSort.isEmpty()) {
                    clipsSort = "recommended";
                }
                sortSegment = clipsSort.startsWith("C4SSort-") ? clipsSort : "C4SSort-" + clipsSort;
            }
        }
        if (keyword == null) {
            keyword = target.keyword;
        }
    }

    private void rememberOrigin(Document doc) {
        if (!ORIGIN.equals(origin) && origin != null && doc.baseUri() != null && !doc.baseUri().isEmpty()) {
            return;
        }
        try {
            if (doc.baseUri() == null || doc.baseUri().isEmpty()) {
                return;
            }
            URL base = new URI(doc.baseUri()).toURL();
            if (base.getHost() != null && base.getHost().toLowerCase(Locale.ROOT).endsWith(getDomain())) {
                origin = base.getProtocol() + "://" + base.getHost();
            }
        } catch (Exception e) {
            logger.debug("Keeping default Clips4Sale origin", e);
        }
    }

    private Document fetchDocument(String pageUrl) throws IOException {
        Http request = Http.url(pageUrl).timeout(30000).referrer(ORIGIN + "/");
        if (!browserCookies.isEmpty()) {
            Map<String, String> merged = new LinkedHashMap<>(browserCookies);
            Map<String, String> configured = request.connection().request().cookies();
            if (configured != null) {
                merged.putAll(configured);
            }
            request.cookies(merged);
        }
        Response response = request.response();
        URL finalUrl = response.url();
        return Jsoup.parse(response.body(), finalUrl.toExternalForm());
    }

    private void loadCookies() {
        if (cookiesLoaded) {
            return;
        }
        cookiesLoaded = true;
        if (!Utils.getConfigBoolean("clips4sale.firefox.cookies", true)) {
            return;
        }
        if (!FirefoxCookieUtils.isSQLiteDriverAvailable()) {
            logger.debug("SQLite JDBC driver not available; cannot read Clips4Sale cookies from Firefox");
            return;
        }
        for (Path profilePath : FirefoxCookieUtils.discoverFirefoxProfiles()) {
            try {
                Map<String, String> profileCookies = FirefoxCookieUtils.readCookiesFromProfile(profilePath,
                        FIREFOX_HOST_PATTERNS);
                if (profileCookies.isEmpty()) {
                    continue;
                }
                browserCookies.putAll(profileCookies);
                logger.info("Loaded {} Clips4Sale cookie(s) from Firefox profile {}",
                        profileCookies.size(), profilePath.getFileName());
            } catch (Exception e) {
                logger.debug("Failed to read Clips4Sale cookies from {}", profilePath.getFileName(), e);
            }
        }
    }

    private static JSONObject remixContext(Document doc) {
        for (Element script : doc.select("script")) {
            String data = script.data();
            int marker = data.indexOf(REMIX_MARKER);
            if (marker < 0) {
                continue;
            }
            int start = data.indexOf('{', marker);
            if (start < 0) {
                continue;
            }
            String json = matchingObject(data, start);
            if (json == null) {
                continue;
            }
            try {
                return new JSONObject(json);
            } catch (JSONException e) {
                logger.error("Clips4Sale remix payload was not JSON", e);
            }
        }
        return null;
    }

    /** Object text starting at {@code start}, which must point at an opening brace. */
    static String matchingObject(String text, int start) {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return text.substring(start, i + 1);
                }
            }
        }
        return null;
    }

    private static boolean isPreviewMp4(String url) {
        if (url == null || url.length() < 8) {
            return false;
        }
        String lower = url.toLowerCase(Locale.ROOT);
        return (lower.startsWith("https://") || lower.startsWith("http://")) && lower.contains(".mp4");
    }

    private static String text(JSONObject object, String key) {
        if (object == null || !object.has(key) || object.isNull(key)) {
            return "";
        }
        return object.optString(key, "");
    }

    static Target parse(URL url) throws MalformedURLException {
        if (url.getHost() == null || !url.getHost().toLowerCase(Locale.ROOT).endsWith("clips4sale.com")) {
            throw new MalformedURLException("Expected a clips4sale studio or clip URL, got " + url);
        }
        List<String> parts = new ArrayList<>();
        for (String part : url.getPath().split("/")) {
            if (!part.isEmpty()) {
                parts.add(part);
            }
        }
        if (parts.isEmpty()) {
            throw new MalformedURLException("Expected a clips4sale studio or clip URL, got " + url);
        }

        Target target = new Target();
        if ("clip".equalsIgnoreCase(parts.get(0)) && parts.size() >= 2 && parts.get(1).matches("\\d+")) {
            target.clip = true;
            target.clipId = parts.get(1);
            return target;
        }
        if (!"studio".equalsIgnoreCase(parts.get(0)) || parts.size() < 3 || !parts.get(1).matches("\\d+")) {
            throw new MalformedURLException(
                    "Expected clips4sale.com/studio/{id}/{name} or /clip/{id}/..., got " + url);
        }
        target.studioId = parts.get(1);
        if (parts.get(2).matches("\\d+")) {
            target.clip = true;
            target.clipId = parts.get(2);
            return target;
        }
        target.slug = parts.get(2);
        if (parts.size() >= 4) {
            target.category = parts.get(3);
        }
        if (parts.size() >= 6) {
            target.sort = parts.get(5);
        }
        if (parts.size() >= 7) {
            target.display = parts.get(6);
        }
        if (parts.size() >= 9 && "search".equalsIgnoreCase(parts.get(7))) {
            target.keyword = parts.get(8);
        }
        return target;
    }

    static final class Target {
        boolean clip;
        String studioId;
        String slug;
        String clipId;
        String category;
        String sort;
        String display;
        String keyword;
    }
}
