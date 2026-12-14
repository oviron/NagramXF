package tw.nekomimi.nekogram.helpers.update;

import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.regex.Pattern;

/**
 * Pure helpers of {@link GitHubReleaseUpdater}: no Android dependencies, covered by unit tests.
 */
public final class GitHubReleaseLogic {

    /**
     * Manifest asset of every release, read through {@code releases/latest/download/}.
     */
    public static final String MANIFEST = "update.json";

    /** Result of {@link #rateLimitRetryAt}: the response is not a rate limit. */
    public static final long NOT_RATE_LIMITED = -1;
    /** Result of {@link #rateLimitRetryAt}: a rate limit without a usable retry time. */
    public static final long RETRY_TIME_UNKNOWN = 0;

    private static final Pattern REPO = Pattern.compile("[A-Za-z0-9-]+/[A-Za-z0-9._-]+");
    private static final Pattern ASSET_NAME = Pattern.compile("[A-Za-z0-9._-]+");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-fA-F]{64}");
    private static final Pattern DIGITS = Pattern.compile("\\d{1,12}");
    private static final String[] KNOWN_ABIS = {"arm64-v8a", "armeabi-v7a", "x86_64", "x86"};

    private GitHubReleaseLogic() {
    }

    /**
     * {@code owner/repo} as used in GitHub URL paths; {@code .} and {@code ..} are rejected.
     */
    public static boolean isValidRepo(String repo) {
        if (repo == null || !REPO.matcher(repo).matches()) {
            return false;
        }
        String name = repo.substring(repo.indexOf('/') + 1);
        return !name.equals(".") && !name.equals("..");
    }

    /**
     * A JSON integer as parsed by {@code org.json} ({@link Integer} or {@link Long}); strings and fractions are not
     * coerced.
     *
     * @return the value, or 0 when it is not an integer
     */
    public static long exactLong(Object value) {
        return value instanceof Integer || value instanceof Long ? ((Number) value).longValue() : 0;
    }

    /**
     * The version code declared by the manifest, or null when it is missing or out of range.
     */
    public static Long validVersionCode(long code) {
        return code > 0 && code <= Integer.MAX_VALUE ? code : null;
    }

    /**
     * A release tag the manifest may declare: non-empty, at most 128 characters, no whitespace or control characters
     * and no characters that would change the meaning of the download URL path.
     */
    public static boolean isValidTag(String tag) {
        if (tag == null || tag.isEmpty() || tag.length() > 128 || tag.equals(".") || tag.equals("..")) {
            return false;
        }
        for (int i = 0; i < tag.length(); i++) {
            char c = tag.charAt(i);
            if (c <= ' ' || c == 0x7f || c == '/' || c == '\\' || c == '?' || c == '#' || c == '%') {
                return false;
            }
        }
        return true;
    }

    /**
     * An asset name usable as is in a download URL: {@code [A-Za-z0-9._-]}, not {@code .} or {@code ..}.
     */
    public static boolean isValidAssetName(String name) {
        return name != null && ASSET_NAME.matcher(name).matches() && !name.equals(".") && !name.equals("..");
    }

    /**
     * @return the lowercase digest, or null when {@code hex} is not a SHA-256 digest
     */
    public static String normalizeSha256(String hex) {
        return hex != null && SHA256.matcher(hex).matches() ? hex.toLowerCase(Locale.ROOT) : null;
    }

    /**
     * Tells a rate limit from other refusals and when to retry.
     *
     * @param code       HTTP status
     * @param retryAfter {@code Retry-After} header: seconds or an HTTP date
     * @param remaining  {@code x-ratelimit-remaining} header
     * @param reset      {@code x-ratelimit-reset} header: epoch seconds
     * @return {@link #NOT_RATE_LIMITED}; {@link #RETRY_TIME_UNKNOWN}; or the epoch milliseconds after which a retry
     * may succeed (the later of the two headers)
     */
    public static long rateLimitRetryAt(int code, String retryAfter, String remaining, String reset, long nowMs) {
        retryAfter = retryAfter == null ? null : retryAfter.trim();
        boolean exhausted = remaining != null && remaining.trim().equals("0");
        if (code != 429 && !(code == 403 && (exhausted || (retryAfter != null && !retryAfter.isEmpty())))) {
            return NOT_RATE_LIMITED;
        }
        long at = RETRY_TIME_UNKNOWN;
        if (retryAfter != null && !retryAfter.isEmpty()) {
            if (DIGITS.matcher(retryAfter).matches()) {
                at = nowMs + Long.parseLong(retryAfter) * 1000;
            } else {
                SimpleDateFormat format = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US);
                format.setTimeZone(TimeZone.getTimeZone("GMT"));
                Date date = format.parse(retryAfter, new ParsePosition(0));
                if (date != null) {
                    at = date.getTime();
                }
            }
        }
        if (exhausted && reset != null && DIGITS.matcher(reset.trim()).matches()) {
            at = Math.max(at, Long.parseLong(reset.trim()) * 1000);
        }
        return at > nowMs ? at : RETRY_TIME_UNKNOWN;
    }

    /**
     * The release decision is made on the version code only: release tags are free-form.
     */
    public static boolean isNewer(long installedVersionCode, Long releaseVersionCode) {
        return releaseVersionCode != null && releaseVersionCode > installedVersionCode;
    }

    public static final class ApkChoice {
        public final String name;
        public final boolean ambiguous;

        private ApkChoice(String name, boolean ambiguous) {
            this.name = name;
            this.ambiguous = ambiguous;
        }

        static final ApkChoice NONE = new ApkChoice(null, false);
        static final ApkChoice AMBIGUOUS = new ApkChoice(null, true);
    }

    /**
     * Picks the APK asset for this device among the APKs whose name contains {@code filter} (case-insensitive; empty
     * or null keeps all APKs):
     * <ol>
     *     <li>the APK for the primary ABI of the device;</li>
     *     <li>else an APK named "universal";</li>
     *     <li>else the APK for the next supported ABI, in the device preference order;</li>
     *     <li>else, only when a filter is set, the single APK left by the filter.</li>
     * </ol>
     * Several APKs matching the same step make the choice ambiguous instead of guessing.
     */
    public static ApkChoice selectApkAsset(List<String> names, String[] supportedAbis, String filter) {
        if (names == null) {
            return ApkChoice.NONE;
        }
        String needle = filter == null ? "" : filter.toLowerCase(Locale.ROOT);
        ArrayList<String> apks = new ArrayList<>();
        for (String name : names) {
            if (name == null) {
                continue;
            }
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.endsWith(".apk") && lower.contains(needle)) {
                apks.add(name);
            }
        }
        // The primary ABI first, then a universal APK (it includes the primary ABI), then the other supported ABIs.
        if (supportedAbis != null && supportedAbis.length > 0 && supportedAbis[0] != null && !supportedAbis[0].isEmpty()) {
            ApkChoice choice = single(apks, supportedAbis[0]);
            if (choice != ApkChoice.NONE) {
                return choice;
            }
        }
        // An APK named after an ABI is not universal, even if "universal" is part of its name.
        ArrayList<String> abiFree = new ArrayList<>();
        for (String apk : apks) {
            if (!mentionsAnyKnownAbi(apk)) {
                abiFree.add(apk);
            }
        }
        ApkChoice universal = single(abiFree, "universal");
        if (universal != ApkChoice.NONE) {
            return universal;
        }
        if (supportedAbis != null) {
            for (int i = 1; i < supportedAbis.length; i++) {
                String abi = supportedAbis[i];
                if (abi == null || abi.isEmpty()) {
                    continue;
                }
                ApkChoice choice = single(apks, abi);
                if (choice != ApkChoice.NONE) {
                    return choice;
                }
            }
        }
        if (!needle.isEmpty() && apks.size() == 1 && !mentionsAnyKnownAbi(apks.get(0))) {
            return new ApkChoice(apks.get(0), false);
        }
        return apks.size() > 1 && needle.isEmpty() && noneMentionsAbi(apks) ? ApkChoice.AMBIGUOUS : ApkChoice.NONE;
    }

    private static ApkChoice single(List<String> apks, String token) {
        String found = null;
        for (String apk : apks) {
            if (containsToken(apk, token)) {
                if (found != null) {
                    return ApkChoice.AMBIGUOUS;
                }
                found = apk;
            }
        }
        return found == null ? ApkChoice.NONE : new ApkChoice(found, false);
    }

    private static boolean noneMentionsAbi(List<String> apks) {
        for (String apk : apks) {
            if (mentionsAnyKnownAbi(apk)) {
                return false;
            }
        }
        return true;
    }

    private static boolean mentionsAnyKnownAbi(String name) {
        for (String abi : KNOWN_ABIS) {
            if (containsToken(name, abi)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whole-token match, so that "x86" does not match inside "x86_64".
     */
    static boolean containsToken(String name, String token) {
        String lower = name.toLowerCase(Locale.ROOT);
        String needle = token.toLowerCase(Locale.ROOT);
        int from = 0;
        while (true) {
            int i = lower.indexOf(needle, from);
            if (i < 0) {
                return false;
            }
            int end = i + needle.length();
            boolean leftOk = i == 0 || !isTokenChar(lower.charAt(i - 1));
            boolean rightOk = end == lower.length() || !isTokenChar(lower.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            from = i + 1;
        }
    }

    private static boolean isTokenChar(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    public static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }

    public static boolean digestMatches(String expectedHex, byte[] actual) {
        if (expectedHex == null || actual == null || expectedHex.length() != actual.length * 2) {
            return false;
        }
        String actualHex = toHex(actual);
        String expected = expectedHex.toLowerCase(Locale.ROOT);
        int diff = 0;
        for (int i = 0; i < expected.length(); i++) {
            diff |= expected.charAt(i) ^ actualHex.charAt(i);
        }
        return diff == 0;
    }
}
