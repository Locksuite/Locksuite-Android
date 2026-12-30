package org.bouncycastle.operator;

import org.bouncycastle.asn1.x509.AlgorithmIdentifier;

public class DefaultDigestAlgorithmIdentifierFinder {
    public DefaultDigestAlgorithmIdentifierFinder() {}
    public AlgorithmIdentifier find(AlgorithmIdentifier sigAlgId) { return new AlgorithmIdentifier(); }
}
