// SPDX-License-Identifier: GPL-3.0-or-later
package org.openkylin.lumen.link;

import android.net.Network;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Locale;
import javax.net.ssl.*;
import javax.security.auth.x500.X500Principal;
import org.json.JSONException;
import org.json.JSONObject;

final class Wire implements Closeable {
  static final String ALIAS = "lumen-link-tls-identity";
  final SSLSocket socket;
  final String remote, local;
  private final DataInputStream input;
  private final DataOutputStream output;
  static byte[] hash(byte[] b) throws GeneralSecurityException {
    return MessageDigest.getInstance("SHA-256").digest(b);
  }
  static String hex(byte[] bytes) {
    StringBuilder out = new StringBuilder();
    for (byte b : bytes) out.append(String.format(Locale.ROOT, "%02x", b & 255));
    return out.toString();
  }
  static String fingerprint(X509Certificate c) throws GeneralSecurityException {
    return hex(hash(c.getEncoded()));
  }
  static JSONObject msg(Object... fields) {
    JSONObject j = new JSONObject();
    try {
      for (int i = 0; i < fields.length; i += 2) j.put((String) fields[i], fields[i + 1]);
    } catch (JSONException invalid) { throw new IllegalArgumentException(invalid); }
    return j;
  }
  static KeyStore identity() throws Exception {
    KeyStore store = KeyStore.getInstance("AndroidKeyStore");
    store.load(null);
    if (!store.containsAlias(ALIAS)) {
      KeyPairGenerator g = KeyPairGenerator.getInstance("EC", "AndroidKeyStore");
      g.initialize(new KeyGenParameterSpec
                       .Builder(ALIAS, KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                       .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                       .setCertificateSubject(new X500Principal("CN=Lumen Link"))
                       // Conscrypt signs the TLS transcript digest using NONEwithECDSA.
                       .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                           KeyProperties.DIGEST_SHA384)
                       .build());
      g.generateKeyPair();
    }
    return store;
  }
  Wire(Network wifi, InetAddress addr, int port, String pin) throws Exception {
    KeyStore ks = identity();
    X509Certificate cert = (X509Certificate) ks.getCertificate(ALIAS);
    local = fingerprint(cert);
    X509KeyManager km = new X509KeyManager() {
      public String chooseClientAlias(String[] types, java.security.Principal[] issuers, Socket s) {
        return ALIAS;
      }
      public String[] getClientAliases(String type, java.security.Principal[] issuers) {
        return new String[] {ALIAS};
      }
      public String chooseServerAlias(String t, java.security.Principal[] i, Socket s) {
        return null;
      }
      public String[] getServerAliases(String t, java.security.Principal[] i) {
        return null;
      }
      public X509Certificate[] getCertificateChain(String alias) {
        return new X509Certificate[] {cert};
      }
      public PrivateKey getPrivateKey(String alias) {
        try {
          return (PrivateKey) ks.getKey(ALIAS, null);
        } catch (Exception e) {
          return null;
        }
      }
    };
    X509TrustManager tm = new X509TrustManager() {
      public X509Certificate[] getAcceptedIssuers() {
        return new X509Certificate[0];
      }
      public void checkClientTrusted(X509Certificate[] c, String a)
          throws java.security.cert.CertificateException {
        throw new java.security.cert.CertificateException();
      }
      public void checkServerTrusted(X509Certificate[] c, String a)
          throws java.security.cert.CertificateException {
        try {
          if (c.length != 1 || (pin != null && !fingerprint(c[0]).equals(pin)))
            throw new GeneralSecurityException();
          c[0].verify(c[0].getPublicKey());
        } catch (GeneralSecurityException e) {
          throw new java.security.cert.CertificateException("Unrecognized identity");
        }
      }
    };
    SSLContext ctx = SSLContext.getInstance("TLSv1.3");
    ctx.init(new KeyManager[] {km}, new TrustManager[] {tm}, null);
    Socket tcp = wifi.getSocketFactory().createSocket();
    try {
      tcp.connect(new InetSocketAddress(addr, port), 4000);
      socket =
          (SSLSocket) ctx.getSocketFactory().createSocket(tcp, addr.getHostAddress(), port, true);
      socket.setEnabledProtocols(new String[] {"TLSv1.3"});
      socket.setSoTimeout(12000);
      socket.startHandshake();
      remote = fingerprint((X509Certificate) socket.getSession().getPeerCertificates()[0]);
      input = new DataInputStream(socket.getInputStream());
      output = new DataOutputStream(socket.getOutputStream());
    } catch (Exception e) {
      tcp.close();
      throw e;
    }
  }
  synchronized void send(int kind, byte[] data) throws IOException {
    if (data.length > 1048576)
      throw new IOException("oversize");
    output.writeByte(kind);
    output.writeInt(data.length);
    output.write(data);
  }
  void send(JSONObject msg) throws IOException {
    send(1, msg.toString().getBytes(StandardCharsets.UTF_8));
  }
  JSONObject read() throws Exception {
    if (input.readUnsignedByte() != 1)
      throw new IOException("unexpected frame");
    int n = input.readInt();
    if (n < 2 || n > 1048576)
      throw new IOException("invalid length");
    byte[] data = new byte[n];
    input.readFully(data);
    return new JSONObject(new String(data, StandardCharsets.UTF_8));
  }
  public void close() throws IOException {
    socket.close();
  }
}
