package tw.nekomimi.nekogram.helpers.update;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

public class GitHubReleaseLogicTest {
    private static final String HASH_A = "f4ed4ca06e27c04c548ae1647e368d065d64e5f5e9e59787b73c2fb8aa6c935e";
    private static final String HASH_B = "0123456789ABCDEF0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String[] ARM64_DEVICE = {"arm64-v8a", "armeabi-v7a", "armeabi"};

    @Test
    public void validatesRepository() {
        assertTrue(GitHubReleaseLogic.isValidRepo("Keeperorowner/NagramXF"));
        assertTrue(GitHubReleaseLogic.isValidRepo("some-user/my.repo_name-2"));
        assertFalse(GitHubReleaseLogic.isValidRepo(""));
        assertFalse(GitHubReleaseLogic.isValidRepo(null));
        assertFalse(GitHubReleaseLogic.isValidRepo("NagramXF"));
        assertFalse(GitHubReleaseLogic.isValidRepo("owner/.."));
        assertFalse(GitHubReleaseLogic.isValidRepo("owner/."));
        assertFalse(GitHubReleaseLogic.isValidRepo("owner/repo/releases"));
        assertFalse(GitHubReleaseLogic.isValidRepo("owner/repo?x=1"));
        assertFalse(GitHubReleaseLogic.isValidRepo("https://github.com/owner/repo"));
    }

    @Test
    public void newerOnlyByVersionCode() {
        assertTrue(GitHubReleaseLogic.isNewer(1255, 1256L));
        assertFalse(GitHubReleaseLogic.isNewer(1255, 1255L));
        assertFalse(GitHubReleaseLogic.isNewer(1255, 1200L));
        assertFalse(GitHubReleaseLogic.isNewer(1255, null));
    }

    @Test
    public void onlyJsonIntegersAreNumbers() {
        assertEquals(100161L, GitHubReleaseLogic.exactLong(100161));
        assertEquals(9999999999L, GitHubReleaseLogic.exactLong(9999999999L));
        assertEquals(0L, GitHubReleaseLogic.exactLong(100161.9));
        assertEquals(0L, GitHubReleaseLogic.exactLong("100161"));
        assertEquals(0L, GitHubReleaseLogic.exactLong(null));
    }

    @Test
    public void versionCodeRange() {
        assertEquals(Long.valueOf(100161L), GitHubReleaseLogic.validVersionCode(100161));
        assertNull(GitHubReleaseLogic.validVersionCode(0));
        assertNull(GitHubReleaseLogic.validVersionCode(-5));
        assertNull(GitHubReleaseLogic.validVersionCode(9999999999L));
    }

    @Test
    public void validatesTagsAndAssetNames() {
        assertTrue(GitHubReleaseLogic.isValidTag("13.4.6-g434028"));
        assertTrue(GitHubReleaseLogic.isValidTag("v13.4.4(1255)"));
        assertFalse(GitHubReleaseLogic.isValidTag(""));
        assertFalse(GitHubReleaseLogic.isValidTag(null));
        assertFalse(GitHubReleaseLogic.isValidTag(".."));
        assertFalse(GitHubReleaseLogic.isValidTag("a/b"));
        assertFalse(GitHubReleaseLogic.isValidTag("a b"));
        assertFalse(GitHubReleaseLogic.isValidTag("a?b"));
        assertFalse(GitHubReleaseLogic.isValidTag("a%2Fb"));
        assertTrue(GitHubReleaseLogic.isValidAssetName("NagramXF-13.4.6-g434028-100161-arm64-v8a.apk"));
        assertFalse(GitHubReleaseLogic.isValidAssetName("NagramXF(1255).apk"));
        assertFalse(GitHubReleaseLogic.isValidAssetName("../x.apk"));
        assertFalse(GitHubReleaseLogic.isValidAssetName(".."));
        assertFalse(GitHubReleaseLogic.isValidAssetName(""));
        assertFalse(GitHubReleaseLogic.isValidAssetName(null));
    }

    @Test
    public void normalizesSha256() {
        assertEquals(HASH_A, GitHubReleaseLogic.normalizeSha256(HASH_A));
        assertEquals(HASH_B.toLowerCase(), GitHubReleaseLogic.normalizeSha256(HASH_B));
        assertNull(GitHubReleaseLogic.normalizeSha256(HASH_A.substring(1)));
        assertNull(GitHubReleaseLogic.normalizeSha256(HASH_A + "0"));
        assertNull(GitHubReleaseLogic.normalizeSha256("z" + HASH_A.substring(1)));
        assertNull(GitHubReleaseLogic.normalizeSha256(null));
    }

    @Test
    public void tellsRateLimitsFromOtherRefusals() {
        long now = 1_797_244_953_000L;
        assertEquals(GitHubReleaseLogic.NOT_RATE_LIMITED, GitHubReleaseLogic.rateLimitRetryAt(403, null, null, null, now));
        assertEquals(GitHubReleaseLogic.NOT_RATE_LIMITED, GitHubReleaseLogic.rateLimitRetryAt(403, null, "12", "1797248000", now));
        assertEquals(GitHubReleaseLogic.NOT_RATE_LIMITED, GitHubReleaseLogic.rateLimitRetryAt(404, "60", "0", null, now));
        assertEquals(GitHubReleaseLogic.NOT_RATE_LIMITED, GitHubReleaseLogic.rateLimitRetryAt(500, null, null, null, now));
        // The response seen on the shared VPN exit: core limit exhausted until the reset time.
        assertEquals(1_797_248_000_000L, GitHubReleaseLogic.rateLimitRetryAt(403, null, "0", "1797248000", now));
        assertEquals(now + 60_000, GitHubReleaseLogic.rateLimitRetryAt(403, "60", null, null, now));
        assertEquals(now + 120_000, GitHubReleaseLogic.rateLimitRetryAt(429, " 120 ", null, null, now));
        assertEquals(1_797_248_000_000L, GitHubReleaseLogic.rateLimitRetryAt(429, "60", "0", "1797248000", now));
        assertEquals(1_797_244_960_000L, GitHubReleaseLogic.rateLimitRetryAt(429, "Mon, 14 Dec 2026 10:42:40 GMT", null, null, now));
        assertEquals(GitHubReleaseLogic.RETRY_TIME_UNKNOWN, GitHubReleaseLogic.rateLimitRetryAt(429, null, null, null, now));
        assertEquals(GitHubReleaseLogic.RETRY_TIME_UNKNOWN, GitHubReleaseLogic.rateLimitRetryAt(429, "soon", null, null, now));
        assertEquals(GitHubReleaseLogic.RETRY_TIME_UNKNOWN, GitHubReleaseLogic.rateLimitRetryAt(403, null, "0", "1700000000", now));
        assertEquals(GitHubReleaseLogic.RETRY_TIME_UNKNOWN, GitHubReleaseLogic.rateLimitRetryAt(403, null, "0", "x", now));
    }

    @Test
    public void digestComparison() throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest("hello".getBytes(StandardCharsets.UTF_8));
        String hex = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";
        assertEquals(hex, GitHubReleaseLogic.toHex(digest));
        assertTrue(GitHubReleaseLogic.digestMatches(hex, digest));
        assertTrue(GitHubReleaseLogic.digestMatches(hex.toUpperCase(), digest));
        assertFalse(GitHubReleaseLogic.digestMatches(HASH_A, digest));
        assertFalse(GitHubReleaseLogic.digestMatches(hex.substring(2), digest));
        assertFalse(GitHubReleaseLogic.digestMatches(null, digest));
    }

    private static String select(List<String> names, String[] abis, String filter) {
        GitHubReleaseLogic.ApkChoice choice = GitHubReleaseLogic.selectApkAsset(names, abis, filter);
        return choice.ambiguous ? "AMBIGUOUS" : choice.name;
    }

    @Test
    public void selectsApkForPreferredAbi() {
        String arm64 = "NagramXF-13.4.4-g85f9b4-100116-arm64-v8a.apk";
        String v7a = "NagramXF-13.4.4-g85f9b4-100116-armeabi-v7a.apk";
        String x86 = "NagramXF-13.4.4-g85f9b4-100116-x86.apk";
        String x8664 = "NagramXF-13.4.4-g85f9b4-100116-x86_64.apk";
        List<String> names = Arrays.asList("SHA256SUMS", v7a, x86, x8664, arm64);
        assertEquals(arm64, select(names, ARM64_DEVICE, ""));
        assertEquals(v7a, select(names, new String[]{"armeabi-v7a", "armeabi"}, null));
        assertEquals(x8664, select(names, new String[]{"x86_64", "x86"}, ""));
        assertEquals(x86, select(names, new String[]{"x86"}, ""));
    }

    @Test
    public void splitApkNamesWithFlavorFilter() {
        // Names produced by the non-canary build: NagramXF-v<name>(<code>)-<flavor>-<abi>.apk, with GitHub replacing
        // the parentheses by dots on upload.
        String normalArm64 = "NagramXF-v13.4.4-abc1234.1255.-normal-arm64-v8a.apk";
        String normalUniversal = "NagramXF-v13.4.4-abc1234.1255.-normal-universal.apk";
        String pluginArm64 = "NagramXF-v13.4.4-abc1234.1255.-plugin-arm64-v8a.apk";
        List<String> both = Arrays.asList(normalArm64, normalUniversal, pluginArm64, "SHA256SUMS");
        assertEquals(normalArm64, select(both, ARM64_DEVICE, "-normal-"));
        assertEquals(pluginArm64, select(both, ARM64_DEVICE, "-PLUGIN-"));
        assertEquals(normalUniversal, select(both, new String[]{"x86_64"}, "-normal-"));
        // Both flavors and no filter: refuse to guess.
        assertEquals("AMBIGUOUS", select(both, ARM64_DEVICE, ""));
        // Only the other flavor published: no update.
        assertNull(select(Collections.singletonList(pluginArm64), ARM64_DEVICE, "-normal-"));
    }

    @Test
    public void canaryApkNamesNeedAFilter() {
        String lite = "NagramXF-v13.4.4-abc1234.1255.-lite.apk";
        String full = "NagramXF-v13.4.4-abc1234.1255.-full.apk";
        List<String> both = Arrays.asList(lite, full, "SHA256SUMS");
        assertEquals(lite, select(both, ARM64_DEVICE, "-lite"));
        assertEquals(full, select(both, ARM64_DEVICE, "-full"));
        assertEquals("AMBIGUOUS", select(both, ARM64_DEVICE, ""));
        // A single flavor-neutral APK is not taken without a filter, it could be another flavor.
        assertNull(select(Collections.singletonList(full), ARM64_DEVICE, ""));
        // Only the other flavor published: no update.
        assertNull(select(Collections.singletonList(full), ARM64_DEVICE, "-lite"));
    }

    @Test
    public void prefersUniversalOverSecondaryAbi() {
        assertEquals("app-universal.apk", select(
                Arrays.asList("app-armeabi-v7a.apk", "app-universal.apk"), ARM64_DEVICE, ""));
        assertEquals("universal-client-x86.apk", select(
                Arrays.asList("universal-client-arm64-v8a.apk", "universal-client-x86.apk"), new String[]{"x86_64", "x86"}, ""));
        assertEquals("app-armeabi-v7a.apk", select(
                Arrays.asList("app-armeabi-v7a.apk", "app-x86.apk"), ARM64_DEVICE, ""));
    }

    @Test
    public void sameAbiTwiceIsAmbiguous() {
        assertEquals("AMBIGUOUS", select(
                Arrays.asList("a-arm64-v8a.apk", "b-arm64-v8a.apk"), ARM64_DEVICE, ""));
    }

    @Test
    public void noMatchingApk() {
        assertNull(select(Arrays.asList("app-x86.apk", "SHA256SUMS"), ARM64_DEVICE, ""));
        assertNull(select(Collections.singletonList("app-x86_64.apk"), new String[]{"x86"}, ""));
        assertNull(select(Collections.singletonList("SHA256SUMS"), ARM64_DEVICE, ""));
        assertNull(select(null, ARM64_DEVICE, ""));
        // A filter does not let an APK for a foreign ABI through.
        assertNull(select(Collections.singletonList("app-lite-x86.apk"), ARM64_DEVICE, "-lite"));
    }
}
