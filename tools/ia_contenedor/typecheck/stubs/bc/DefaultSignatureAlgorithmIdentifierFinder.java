package org.bouncycastle.operator;

import org.bouncycastle.asn1.x509.AlgorithmIdentifier;

public class DefaultSignatureAlgorithmIdentifierFinder {
    public DefaultSignatureAlgorithmIdentifierFinder() {}
    public AlgorithmIdentifier find(String sigAlgName) { return new AlgorithmIdentifier(); }
}
