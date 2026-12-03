import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.security.CodeSigner;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Locale;
import java.util.jar.JarFile;
import java.util.regex.Pattern;

/** Verify a Play upload bundle against a known upload certificate. Requires JDK 17. */
public class CheckReleaseBundle {
    private static final Pattern SIGNING_METADATA =
            Pattern.compile("META-INF/(?:MANIFEST\\.MF|[^/]+\\.(?:SF|RSA|DSA|EC)|SIG-[^/]+)");

    public static void main(String[] args) {
        if (args.length != 2) {
            System.err.println("Usage: java app/CheckReleaseBundle.java BUNDLE.aab EXPECTED_SHA256");
            System.exit(2);
        }
        String fingerprint = args[1].replace(":", "");
        if (!fingerprint.matches("[A-Fa-f0-9]{64}")) {
            System.err.println("Supply the upload certificate's 64-digit SHA-256 fingerprint.");
            System.exit(2);
        }

        try {
            int count = verify(Path.of(args[0]), HexFormat.of().parseHex(fingerprint));
            System.out.printf("Verified %d signed bundle files against SHA-256 %s.%n", count, fingerprint);
        } catch (SecurityException error) {
            System.err.println("Signature verification failed. " + error.getMessage());
            System.exit(1);
        } catch (IOException | GeneralSecurityException error) {
            System.err.println(error.getMessage());
            System.exit(1);
        }
    }

    private static int verify(Path path, byte[] expected) throws IOException, GeneralSecurityException {
        var digest = MessageDigest.getInstance("SHA-256");
        var names = new HashSet<String>();
        int signedFiles = 0;
        try (var bundle = new JarFile(path.toFile(), true)) {
            var config = bundle.getJarEntry("BundleConfig.pb");
            var manifest = bundle.getJarEntry("base/manifest/AndroidManifest.xml");
            if (config == null || config.isDirectory() || manifest == null || manifest.isDirectory()) {
                throw new IOException("Missing Android bundle configuration or base manifest.");
            }
            var entries = bundle.entries();
            while (entries.hasMoreElements()) {
                var entry = entries.nextElement();
                String name = entry.getName();
                if (!names.add(name)) throw new IOException("Duplicate bundle entry: " + name);
                if (entry.isDirectory() || SIGNING_METADATA.matcher(name.toUpperCase(Locale.ROOT)).matches()) continue;

                // JarFile verifies the entry when its stream is read to the end.
                try (var input = bundle.getInputStream(entry)) {
                    input.transferTo(OutputStream.nullOutputStream());
                }
                var signers = entry.getCodeSigners();
                if (signers == null || signers.length == 0) throw new IOException("Unsigned bundle entry: " + name);
                if (!hasExpectedSigner(signers, expected, digest)) {
                    throw new IOException("Bundle entry signer does not match the expected certificate: " + name);
                }
                signedFiles++;
            }
        }
        return signedFiles;
    }

    private static boolean hasExpectedSigner(CodeSigner[] signers, byte[] expected, MessageDigest digest)
            throws GeneralSecurityException {
        for (var signer : signers) {
            var leaf = signer.getSignerCertPath().getCertificates().get(0);
            if (MessageDigest.isEqual(digest.digest(leaf.getEncoded()), expected)) return true;
        }
        return false;
    }
}
