package org.bouncycastle.operator.jcajce;

import org.bouncycastle.operator.ContentSigner;
import java.security.PrivateKey;
import java.security.Provider;

public class JcaContentSignerBuilder {
    public JcaContentSignerBuilder(String signatureAlgorithm) {}
    public JcaContentSignerBuilder setProvider(Provider provider) { return this; }
    public ContentSigner build(PrivateKey privateKey) { return null; }
}
