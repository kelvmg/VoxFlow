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

    @Test
    public void cutOffSchemeIsNotAHost() {
        // A half-typed URL used to yield "https" as a host, so a key could be
        // saved and bound to nothing.
        assertEquals("", PostProcessingSettings.hostOf("https:/"));
        assertEquals("", PostProcessingSettings.hostOf("https:"));
        assertEquals("", PostProcessingSettings.hostOf("http:/"));
        assertEquals("", PostProcessingSettings.hostOf("https:///v1"));
    }

    @Test
    public void rejectsAPortThatIsNotANumber() {
        assertEquals("", PostProcessingSettings.hostOf("api.example.org:abc"));
        assertEquals("", PostProcessingSettings.hostOf("api.example.org:"));
        assertEquals("api.example.org",
                PostProcessingSettings.hostOf("api.example.org:443"));
    }

    @Test
    public void schemeWithAPortIsNotAHost() {
        // "https:443" is a cut-off address: URI has no host for it, and the
        // manual parser must not turn the scheme into a host name.
        assertEquals("", PostProcessingSettings.hostOf("https:443"));
        assertEquals("", PostProcessingSettings.hostOf("http:8080/v1"));
    }

    @Test
    public void schemeWithAnUnfinishedPortIsNotAHost() {
        // A full address with a colon but no port number still names no
        // server: opening the key field for it would accept a key that can
        // never be used.
        assertEquals("", PostProcessingSettings.hostOf("https://example.org:"));
        assertEquals("", PostProcessingSettings.hostOf("https://example.org:/v1"));
        assertEquals("example.org",
                PostProcessingSettings.hostOf("https://example.org:443/v1"));
    }

    @Test
    public void junkIsNotAHost() {
        assertEquals("", PostProcessingSettings.hostOf("?"));
        assertEquals("", PostProcessingSettings.hostOf("..."));
        assertEquals("", PostProcessingSettings.hostOf(".example.org"));
        assertEquals("", PostProcessingSettings.hostOf("example.org."));
        assertEquals("", PostProcessingSettings.hostOf("exa mple.org"));
    }

    @Test
    public void keepsAPlainHostAndPort() {
        assertEquals("localhost",
                PostProcessingSettings.hostOf("localhost:11434"));
        assertEquals("192.168.1.5",
                PostProcessingSettings.hostOf("192.168.1.5:8080"));
    }

    @Test
    public void keepsABracketedIpv6Host() {
        assertEquals("[::1]", PostProcessingSettings.hostOf("http://[::1]:8080/v1"));
    }

    @Test
    public void keepsAFullIpv6HostWithAPort() {
        // The brackets keep the inner colons, so a full address is not cut at
        // its last colon and mistaken for a port.
        assertEquals("[2001:db8::1]",
                PostProcessingSettings.hostOf("http://[2001:db8::1]:443/v1"));
        assertEquals("[::1]", PostProcessingSettings.hostOf("[::1]"));
    }

    @Test
    public void rejectsAHostWithAnEmptyLabel() {
        // URI has no host for these, and the key field must not open for a
        // string that only looks like a name.
        assertEquals("", PostProcessingSettings.hostOf("example..org:443"));
        assertEquals("", PostProcessingSettings.hostOf("http://example..org:443/v1"));
        assertEquals("", PostProcessingSettings.hostOf(".example.org:443"));
    }

    @Test
    public void rejectsANestedUrlAfterACutOffScheme() {
        // "://" appears only in the query. The whole string is not an address
        // with a host, so the key field must stay closed.
        assertEquals("", PostProcessingSettings.hostOf(
                "https:/v1?next=https://example.org"));
        assertEquals("", PostProcessingSettings.hostOf(
                "https:/v1#https://example.org"));
    }

    @Test
    public void rejectsAPartAfterAQueryMarkWithoutAScheme() {
        // "https:" before "?" is a cut-off scheme, not a user name. The part
        // after "@" inside the query must not be taken for a host.
        assertEquals("", PostProcessingSettings.hostOf(
                "https:?contact=qa@example.org"));
        assertEquals("", PostProcessingSettings.hostOf(
                "https:?next=https://example.org"));
    }

    @Test
    public void acceptsAPortWithLeadingZerosAndRejectsAnImpossibleOne() {
        assertEquals("example.org",
                PostProcessingSettings.hostOf("https://example.org:000443/v1"));
        assertEquals("", PostProcessingSettings.hostOf("https://example.org:65536/v1"));
        assertEquals("", PostProcessingSettings.hostOf(
                "https://example.org:99999999999999999999/v1"));
    }

    @Test
    public void rejectsABracketedNameThatIsNotAnAddress() {
        assertEquals("", PostProcessingSettings.hostOf("[a]:8080"));
        assertEquals("", PostProcessingSettings.hostOf("http://[a]/v1"));
        assertEquals("", PostProcessingSettings.hostOf("[a]"));
    }

    @Test
    public void aBackslashEndsTheHostLikeTheAndroidUrlParserDoes() {
        // Android reads a backslash as the start of the path, so the key check
        // must not see a host the connection will not use.
        assertEquals("good.example", PostProcessingSettings.hostOf(
                "https://good.example\\@evil.example/v1"));
        assertEquals("good.example", PostProcessingSettings.hostOf(
                "good.example\\@evil.example/v1"));
    }

    @Test
    public void boundPairYieldsTheKeyOnlyForItsHost() {
        String[] pair = {"api.openai.com", "sample-value"};
        assertEquals("sample-value", PostProcessingSettings.keyFor(
                "https://api.openai.com/v1", pair));
        assertEquals("", PostProcessingSettings.keyFor(
                "https://openrouter.ai/api/v1", pair));
        assertEquals("", PostProcessingSettings.keyFor("", pair));
    }

    @Test
    public void keyWithoutHostIsNeverUsedForARequest() {
        // A key inherited from 0.5.0 has no host in the encrypted value. Using
        // it would send it to whatever server the address points at now.
        String[] legacy = {"", "sample-value"};
        assertEquals("", PostProcessingSettings.keyFor(
                "https://api.openai.com/v1", legacy));
        assertEquals("", PostProcessingSettings.keyFor("", legacy));
        assertEquals("", PostProcessingSettings.keyFor(null, null));
        assertEquals("", PostProcessingSettings.keyFor(
                "https://api.openai.com/v1", new String[]{"api.openai.com", ""}));
    }
}
