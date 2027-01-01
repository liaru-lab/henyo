package link.liaru.henyo;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

final class DeliveryPolicy {
    private DeliveryPolicy() {}

    static void append(File file, long offset, long size, byte[] chunk) throws IOException {
        if (offset != file.length()) throw new IllegalArgumentException("offset_conflict");
        if (chunk.length == 0 || chunk.length > size - offset) throw new IllegalArgumentException("invalid_chunk");
        try (FileOutputStream out = new FileOutputStream(file, true)) {
            out.write(chunk);
        }
    }

    static void checkUpdate(String signer, String installedSigner, long version, long installedVersion) {
        if (!signer.equals(installedSigner)) throw new IllegalArgumentException("signer_mismatch");
        if (version <= installedVersion) throw new IllegalArgumentException("version_not_newer");
    }

    static boolean automatic(int sdk, boolean installed, boolean allowed, String signer, String trusted) {
        return sdk >= 31 && installed && allowed && !signer.isEmpty() && signer.equals(trusted);
    }
}
