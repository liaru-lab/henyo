package link.liaru.henyo;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;

public final class DeliveryPolicyTest {
    interface Attempt { void run() throws Exception; }

    private static void rejects(String reason, Attempt attempt) throws Exception {
        try {
            attempt.run();
            throw new AssertionError(reason);
        } catch (IllegalArgumentException expected) {
            assert reason.equals(expected.getMessage());
        }
    }

    public static void main(String[] args) throws Exception {
        assert BearerAuthPolicy.requiresRemoteBearer("POST", "/v1/delivery");
        assert BearerAuthPolicy.requiresRemoteBearer("GET", "/v1/delivery?status");
        File file = new File(args[0], "upload");
        DeliveryPolicy.append(file, 0, 3, new byte[]{1, 2});
        rejects("offset_conflict", () -> DeliveryPolicy.append(file, 0, 3, new byte[]{1}));
        rejects("invalid_chunk", () -> DeliveryPolicy.append(file, 2, 3, new byte[]{3, 4}));
        DeliveryPolicy.append(file, 2, 3, new byte[]{3});
        assert Arrays.equals(Files.readAllBytes(file.toPath()), new byte[]{1, 2, 3});
        DeliveryPolicy.checkUpdate("a", "a", 3, 2);
        rejects("signer_mismatch", () -> DeliveryPolicy.checkUpdate("b", "a", 3, 2));
        rejects("version_not_newer", () -> DeliveryPolicy.checkUpdate("a", "a", 2, 2));
        rejects("version_not_newer", () -> DeliveryPolicy.checkUpdate("a", "a", 1, 2));
        assert !DeliveryPolicy.automatic(30, true, true, "a", "a");
        assert !DeliveryPolicy.automatic(31, false, true, "a", "a");
        assert !DeliveryPolicy.automatic(31, true, false, "a", "a");
        assert !DeliveryPolicy.automatic(31, true, true, "a", "b");
        assert DeliveryPolicy.automatic(31, true, true, "a", "a");
    }
}
