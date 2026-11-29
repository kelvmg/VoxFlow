package dev.voxflow.app;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

/**
 * The API key is bound to the host of the endpoint. These checks cover the
 * parsing that decides whether the stored key may be used for this address.
 */
public class PostProcessingSettingsHostTest {

    @Test
    public void readsTheHostOfAFullUrl() {
        assertEquals("api.openai.com",
                PostProcessingSettings.hostOf("https://api.openai.com/v1"));
    }

    @Test
    public void ignoresPathAndPort() {
        assertEquals("localhost",
                PostProcessingSettings.hostOf("http://localhost:8080/v1"));
        assertEquals("localhost",
                PostProcessingSettings.hostOf("http://localhost:11434"));
    }

    @Test
    public void normalisesCase() {
        assertEquals("openrouter.ai",
                PostProcessingSettings.hostOf("https://OpenRouter.AI/api/v1"));
    }

    @Test
    public void acceptsAHalfTypedAddress() {
        assertEquals("192.168.1.5", PostProcessingSettings.hostOf("192.168.1.5:8080/v1"));
        assertEquals("example.org", PostProcessingSettings.hostOf("https://example.org"));
    }

    @Test
    public void differentHostsStayDifferent() {
        String first = PostProcessingSettings.hostOf("https://api.openai.com/v1");
        String second = PostProcessingSettings.hostOf("https://openrouter.ai/api/v1");
        assertEquals(false, first.equals(second));
    }

    @Test
    public void hostedKeyMatchesOnlyItsOwnHost() {
        assertEquals(true, PostProcessingSettings.hostMatches(
                "https://api.openai.com/v1", "api.openai.com"));
        assertEquals(true, PostProcessingSettings.hostMatches(
                "https://API.OPENAI.COM/v1/chat", "api.openai.com"));
        assertEquals(false, PostProcessingSettings.hostMatches(
                "https://openrouter.ai/api/v1", "api.openai.com"));
        assertEquals(false, PostProcessingSettings.hostMatches(
                "https://api.openai.com/v1", ""));
        assertEquals(false, PostProcessingSettings.hostMatches("", "api.openai.com"));
    }

    @Test
    public void emptyAddressHasNoHost() {
        assertEquals("", PostProcessingSettings.hostOf(""));
        assertEquals("", PostProcessingSettings.hostOf(null));
        assertEquals("", PostProcessingSettings.hostOf("https://"));
    }
}
