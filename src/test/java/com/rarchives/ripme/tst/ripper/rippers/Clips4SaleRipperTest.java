package com.rarchives.ripme.tst.ripper.rippers;

import java.io.IOException;
import java.net.URI;
import java.net.URL;
import java.util.List;

import com.rarchives.ripme.ripper.rippers.Clips4SaleRipper;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

public class Clips4SaleRipperTest extends RippersTest {

    private static final String STUDIO = "https://l.clips4sale.com/studio/41115/beckylesabre";
    private static final String STUDIO_PAGE = "https://www.clips4sale.com/studio/41115/becky-lesabre-dot-net"
            + "/Cat0-AllCategories/Page2/C4SSort-recommended/Limit24/search/arm+floats";
    private static final String CLIP = "https://www.clips4sale.com/studio/41115/34593429/some-clip";
    private static final String LANDER_CLIP = "https://l.clips4sale.com/clip/34593429/some-clip";

    @Test
    public void testCanRipAndGid() throws Exception {
        Clips4SaleRipper ripper = new Clips4SaleRipper(uri(STUDIO));
        Assertions.assertTrue(ripper.canRip(uri(STUDIO)));
        Assertions.assertTrue(ripper.canRip(uri(CLIP)));
        Assertions.assertTrue(ripper.canRip(uri(LANDER_CLIP)));
        Assertions.assertFalse(ripper.canRip(uri("https://www.clips4sale.com/")));
        Assertions.assertFalse(ripper.canRip(uri("https://example.com/studio/41115/name")));

        Assertions.assertEquals("41115_beckylesabre", ripper.getGID(uri(STUDIO)));
        Assertions.assertEquals("41115_becky-lesabre-dot-net", ripper.getGID(uri(STUDIO_PAGE)));
        Assertions.assertEquals("34593429", ripper.getGID(uri(CLIP)));
        Assertions.assertEquals("34593429", ripper.getGID(uri(LANDER_CLIP)));
    }

    @Test
    public void testAlbumTitleIgnoresPaging() throws Exception {
        Clips4SaleRipper ripper = new Clips4SaleRipper(uri(STUDIO));
        Assertions.assertEquals("clips4sale_41115_beckylesabre", ripper.getAlbumTitle(uri(STUDIO)));
        Assertions.assertEquals("clips4sale_41115_becky-lesabre-dot-net", ripper.getAlbumTitle(uri(STUDIO_PAGE)));
        Assertions.assertEquals("clips4sale_34593429", ripper.getAlbumTitle(uri(CLIP)));
    }

    @Test
    public void testStudioPageSelectsPreviewMp4sAndNextPage() throws Exception {
        Clips4SaleRipper ripper = new Clips4SaleRipper(uri(STUDIO));
        List<String> urls = ripper.getURLsFromPage(studioFixture());

        Assertions.assertEquals(List.of(
                "https://imagecdn.clips4sale.com/accounts99/41115/clips_previews/prev_111.mp4",
                "https://imagecdn.clips4sale.com/accounts99/41115/clips_previews/prev_222.mp4"),
                urls);
        Assertions.assertEquals(
                "https://www.clips4sale.com/studio/41115/example-studio/Cat0-AllCategories/Page2/C4SSort-recommended/Limit24",
                ripper.listingPageUrl(2));
        Assertions.assertEquals("111_First clip", ripper.fileNameFor("111", "First clip"));
        Assertions.assertEquals("222", ripper.fileNameFor("222", "///"));

        // A repeat of the same clips is the end of the listing, not another page.
        Assertions.assertTrue(ripper.getURLsFromPage(studioFixture()).isEmpty());
        Assertions.assertThrows(IOException.class, () -> ripper.getNextPage(studioFixture()));
    }

    @Test
    public void testFilteredStudioKeepsItsSortAndSearch() throws Exception {
        Clips4SaleRipper ripper = new Clips4SaleRipper(uri(STUDIO_PAGE));
        ripper.getURLsFromPage(studioFixture());
        Assertions.assertEquals(
                "https://www.clips4sale.com/studio/41115/example-studio/Cat0-AllCategories/Page3/"
                        + "C4SSort-recommended/Limit24/search/arm+floats",
                ripper.listingPageUrl(3));
    }

    @Test
    public void testClipPageIsASinglePreview() throws Exception {
        Clips4SaleRipper ripper = new Clips4SaleRipper(uri(CLIP));
        List<String> urls = ripper.getURLsFromPage(clipFixture());
        Assertions.assertEquals(List.of(
                "https://imagecdn.clips4sale.com/accounts99/41115/clips_previews/prev_34593429.mp4"),
                urls);
        Assertions.assertThrows(IOException.class, () -> ripper.getNextPage(clipFixture()));
    }

    private static Document studioFixture() {
        return Jsoup.parse("<script>window.__remixContext = {\"state\":{\"loaderData\":{"
                + "\"routes/($lang).studio.$id_.$studioSlug.$\":{"
                + "\"studioId\":41115,\"studioSlug\":\"example-studio\",\"page\":1,\"clipsSort\":\"recommended\","
                + "\"clips\":["
                + "{\"clipId\":\"111\",\"title\":\"First clip\","
                + "\"previewLink\":\"https://imagecdn.clips4sale.com/thumb_111.jpg\","
                + "\"customPreviewUrl\":\"https://imagecdn.clips4sale.com/accounts99/41115/clips_previews/prev_111.mp4\"},"
                + "{\"clipId\":\"222\",\"title\":\"Second\","
                + "\"customPreviewUrl\":\"\","
                + "\"cdn_preview_link\":\"https://imagecdn.clips4sale.com/accounts99/41115/clips_previews/prev_222.mp4\"},"
                + "{\"clipId\":\"333\",\"title\":\"No preview\",\"previewLink\":\"https://imagecdn.clips4sale.com/thumb_333.jpg\"}"
                + "]}}}};</script>");
    }

    private static Document clipFixture() {
        return Jsoup.parse("<script>window.__remixContext = {\"state\":{\"loaderData\":{"
                + "\"routes/($lang).studio.$id_.$clipId.$clipSlug\":{"
                + "\"studioId\":41115,\"clipId\":\"34593429\","
                + "\"clip\":{\"clipId\":\"34593429\",\"title\":\"One clip\","
                + "\"customPreviewUrl\":\"https://imagecdn.clips4sale.com/accounts99/41115/clips_previews/prev_34593429.mp4\"},"
                + "\"similarStoreClips\":[{\"clipId\":\"999\",\"customPreviewUrl\":\"https://imagecdn.clips4sale.com/prev_999.mp4\"}]"
                + "}}}};</script>");
    }

    private static URL uri(String url) throws Exception {
        return new URI(url).toURL();
    }
}
