package android.util;

/**
 * {@code android.util.Base64} for host unit tests, where android.jar's stub only throws: the
 * methods and flags the SDK uses, over {@link java.util.Base64}. Test classes come before
 * android.jar on the unit-test classpath, so the SDK's calls land here, as {@code org.json}'s land
 * in the real library. Lets a wallet sign in to a stub SSP (the challenge and its signature).
 */
public final class Base64 {
    public static final int DEFAULT = 0;
    public static final int NO_PADDING = 1;
    public static final int NO_WRAP = 2;
    public static final int URL_SAFE = 8;

    private Base64() {}

    /** Either alphabet, padded or not, as Android decodes. */
    public static byte[] decode(String str, int flags) {
        java.util.Base64.Decoder decoder = (flags & URL_SAFE) != 0 ? java.util.Base64.getUrlDecoder() : java.util.Base64.getDecoder();
        return decoder.decode(str.replaceAll("\\s", ""));
    }

    /** Only {@link #NO_WRAP}, as the SDK encodes: Android breaks longer lines otherwise. */
    public static String encodeToString(byte[] input, int flags) {
        if ((flags & NO_WRAP) == 0) {
            throw new UnsupportedOperationException("this stand-in encodes with NO_WRAP only");
        }
        java.util.Base64.Encoder encoder = (flags & URL_SAFE) != 0 ? java.util.Base64.getUrlEncoder() : java.util.Base64.getEncoder();
        return ((flags & NO_PADDING) != 0 ? encoder.withoutPadding() : encoder).encodeToString(input);
    }
}
