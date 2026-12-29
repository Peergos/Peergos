package peergos.server.webdav;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import peergos.server.util.Logging;

import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.logging.Level;
import java.util.logging.Logger;

/** The bridge's certificate for localhost, as macOS Contacts only speaks CardDAV over TLS. It is
 *  kept, so a user who trusted it once is not asked again. */
public class LocalTls {
    private static final Logger LOG = Logging.LOG();

    public static final String FILENAME = "mount-tls.p12";
    // the file's permissions protect the key, not this
    public static final char[] PASSWORD = "peergos-mount".toCharArray();
    private static final String ALIAS = "localhost";
    // macOS refuses a TLS server certificate valid for longer than 825 days, even one the user trusts
    private static final Duration VALIDITY = Duration.ofDays(820);
    private static final Duration RENEW_BEFORE = Duration.ofDays(30);

    public static KeyStore loadOrCreate(Path file) throws Exception {
        if (Files.exists(file)) {
            try {
                KeyStore ks = KeyStore.getInstance("PKCS12");
                try (InputStream in = Files.newInputStream(file)) {
                    ks.load(in, PASSWORD);
                }
                X509Certificate cert = (X509Certificate) ks.getCertificate(ALIAS);
                if (cert != null && cert.getNotAfter().toInstant().isAfter(Instant.now().plus(RENEW_BEFORE)))
                    return ks;
            } catch (Exception e) {
                LOG.log(Level.WARNING, "Replacing unreadable bridge certificate " + file, e);
            }
        }
        KeyStore ks = generate();
        save(ks, file);
        return ks;
    }

    private static KeyStore generate() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("EC");
        kpg.initialize(new ECGenParameterSpec("secp256r1"));
        KeyPair keys = kpg.generateKeyPair();

        X500Name name = new X500Name("CN=Peergos localhost");
        Instant now = Instant.now();
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(name,
                new BigInteger(64, new SecureRandom()), Date.from(now), Date.from(now.plus(VALIDITY)),
                name, keys.getPublic());
        // macOS ignores the common name and requires the names, server auth usage and an end entity
        builder.addExtension(Extension.subjectAlternativeName, false, new GeneralNames(new GeneralName[]{
                new GeneralName(GeneralName.dNSName, "localhost"),
                new GeneralName(GeneralName.iPAddress, "127.0.0.1"),
                new GeneralName(GeneralName.iPAddress, "::1")}));
        builder.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(KeyPurposeId.id_kp_serverAuth));
        builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.digitalSignature));
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
        ContentSigner signer = new JcaContentSignerBuilder("SHA256withECDSA").build(keys.getPrivate());
        X509Certificate cert = new JcaX509CertificateConverter().getCertificate(builder.build(signer));

        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry(ALIAS, keys.getPrivate(), PASSWORD, new Certificate[]{cert});
        return ks;
    }

    private static void save(KeyStore ks, Path file) throws Exception {
        Path dir = file.toAbsolutePath().getParent();
        FileAttribute<?>[] ownerOnly = dir.getFileSystem().supportedFileAttributeViews().contains("posix") ?
                new FileAttribute<?>[]{PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))} :
                new FileAttribute<?>[0];
        Path tmp = Files.createTempFile(dir, FILENAME, ".tmp", ownerOnly);
        try {
            try (OutputStream out = Files.newOutputStream(tmp)) {
                ks.store(out, PASSWORD);
            }
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }
}
