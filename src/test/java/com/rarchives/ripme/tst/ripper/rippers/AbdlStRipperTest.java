package com.rarchives.ripme.tst.ripper.rippers;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.jsoup.Jsoup;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.rarchives.ripme.ripper.AbstractRipper;
import com.rarchives.ripme.ripper.rippers.AbdlStRipper;

public class AbdlStRipperTest extends RippersTest {

    private static final String MODEL = "https://abdl.st/model/princess-starry";

    @Test
    public void testGetGID() throws IOException, URISyntaxException {
        URL model = new URI(MODEL).toURL();
        AbdlStRipper ripper = new AbdlStRipper(model);
        Assertions.assertEquals("princess-starry", ripper.getGID(model));
        Assertions.assertEquals("princess-starry",
                ripper.getGID(new URI(MODEL + "?page=2").toURL()));
        Assertions.assertEquals("princess-starry-yoga-pants-leak-during-workout",
                ripper.getGID(new URI("https://www.abdl.st/video/princess-starry-yoga-pants-leak-during-workout/").toURL()));
        Assertions.assertEquals("gym-workout",
                ripper.getGID(new URI("https://abdl.st/tag/gym-%2F-workout").toURL()));
        Assertions.assertEquals("videos_views-desc",
                ripper.getGID(new URI("https://abdl.st/videos?sort=views-desc").toURL()));
        Assertions.assertEquals("recommended",
                ripper.getGID(new URI("https://abdl.st/recommended").toURL()));
        Assertions.assertThrows(java.net.MalformedURLException.class,
                () -> ripper.getGID(new URI("https://abdl.st/premium").toURL()));
        Assertions.assertFalse(ripper.canRip(new URI("https://img.abdl.st/static/1/clip-preview.mp4").toURL()));
    }

    @Test
    public void testSanitizeURL() throws IOException, URISyntaxException {
        AbdlStRipper ripper = new AbdlStRipper(new URI(MODEL).toURL());
        URL sanitized = ripper.sanitizeURL(new URI("http://www.abdl.st/model/princess-starry?page=2#top").toURL());
        Assertions.assertEquals("https://abdl.st/model/princess-starry?page=2", sanitized.toExternalForm());
    }

    @Test
    public void testExtractPreviewUrlsAndNextPage() throws IOException, URISyntaxException {
        String html = """
                <!DOCTYPE html>
                <html><head>
                <link rel="next" href="https://abdl.st/model/princess-starry?page=2"/>
                </head><body>
                <script>
                self.__next_f.push([1,"{\\"id\\":10352,\\"previewVideo\\":\\"princess-starry-wifes-surprise-abdl-messing-preview.mp4\\"}"])
                </script>
                <a href="https://img.abdl.st/static/10354/princess-starry-yoga-pants-leak-during-workout-preview.mp4">a</a>
                <a href="https://img.abdl.st/static/10354/princess-starry-yoga-pants-leak-during-workout-preview.mp4">dup</a>
                <video src="https://img.abdl.st/static/10353/princess-starry-witch-mommy-turns-you-baby-preview.mp4"></video>
                </body></html>
                """;
        var doc = Jsoup.parse(html, MODEL);
        List<String> urls = AbdlStRipper.extractPreviewUrls(doc.outerHtml());
        Assertions.assertEquals(List.of(
                "https://img.abdl.st/static/10354/princess-starry-yoga-pants-leak-during-workout-preview.mp4",
                "https://img.abdl.st/static/10353/princess-starry-witch-mommy-turns-you-baby-preview.mp4",
                "https://img.abdl.st/static/10352/princess-starry-wifes-surprise-abdl-messing-preview.mp4"),
                urls);
        Assertions.assertEquals("https://abdl.st/model/princess-starry?page=2", AbdlStRipper.nextPageUrl(doc));
        Assertions.assertNull(AbdlStRipper.nextPageUrl(Jsoup.parse("<html></html>")));

        AbdlStRipper ripper = new AbdlStRipper(new URI(MODEL).toURL());
        Assertions.assertEquals(urls, ripper.getURLsFromPage(doc));
    }

    @Test
    public void testRipperSelection() throws Exception {
        URL url = new URI(MODEL).toURL();
        AbstractRipper ripper = AbstractRipper.getRipper(url);
        Assertions.assertInstanceOf(AbdlStRipper.class, ripper);
    }

    @Test
    public void testFirefoxUserAgent(@TempDir Path profile) throws IOException {
        Files.writeString(profile.resolve("compatibility.ini"), "LastVersion=162.0.1_20261201000000/20261201000000\n");
        String ua = AbdlStRipper.firefoxUserAgent(profile);
        Assertions.assertNotNull(ua);
        Assertions.assertTrue(ua.contains("rv:162.0"));
        Assertions.assertTrue(ua.contains("Firefox/162.0"));
        Assertions.assertNull(AbdlStRipper.firefoxUserAgent(profile.resolve("missing")));
    }
}
