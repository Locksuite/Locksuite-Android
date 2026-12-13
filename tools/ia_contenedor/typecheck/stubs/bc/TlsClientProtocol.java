package org.bouncycastle.tls;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

public class TlsClientProtocol {
    public TlsClientProtocol(InputStream input, OutputStream output) {}
    public void connect(TlsClient tlsClient) throws IOException {}
    public InputStream getInputStream() { return null; }
    public OutputStream getOutputStream() { return null; }
    public void close() throws IOException {}
}
