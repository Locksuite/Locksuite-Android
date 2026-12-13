package org.bouncycastle.tls;

public class SignatureScheme {
    public static final int rsa_pss_rsae_sha256 = 0x0804;
    public static final int rsa_pss_rsae_sha384 = 0x0805;
    public static final int rsa_pss_rsae_sha512 = 0x0806;
    public static final int rsa_pss_pss_sha256 = 0x0809;
    public static final int rsa_pss_pss_sha384 = 0x080a;
    public static final int rsa_pss_pss_sha512 = 0x080b;

    public static int from(SignatureAndHashAlgorithm sigAndHashAlg) { return rsa_pss_rsae_sha256; }
    public static short getHashAlgorithm(int signatureScheme) { return 8; }
    public static short getSignatureAlgorithm(int signatureScheme) { return 4; }
    public static boolean isRSAPSS(int signatureScheme) { return true; }
}
