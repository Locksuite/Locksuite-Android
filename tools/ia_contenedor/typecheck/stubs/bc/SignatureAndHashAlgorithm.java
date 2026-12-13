package org.bouncycastle.tls;

public class SignatureAndHashAlgorithm {
    public static final SignatureAndHashAlgorithm rsa_pss_rsae_sha256 = new SignatureAndHashAlgorithm((short) 8, (short) 4);
    public SignatureAndHashAlgorithm(short hash, short signature) {}
    public static SignatureAndHashAlgorithm getInstance(short hash, short signature) {
        return new SignatureAndHashAlgorithm(hash, signature);
    }
}
