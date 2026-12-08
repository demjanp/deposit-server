package deposit.common;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

/** Inspect physical publications without consulting Deposit resource records. */
public final class StoredResourceTestFiles {
    private StoredResourceTestFiles() {}

    public static Set<String> ids(Path root) throws IOException {
        var ids = new HashSet<String>();
        try (var paths = Files.walk(root)) {
            for (Path marker : paths.filter(path -> path.getFileName().toString().equals("0=ocfl_object_1.1")).toList()) {
                var inventory = Json.read(Files.readString(marker.resolveSibling("inventory.json")));
                ids.add((String) inventory.get("id"));
            }
        }
        return ids;
    }
}
