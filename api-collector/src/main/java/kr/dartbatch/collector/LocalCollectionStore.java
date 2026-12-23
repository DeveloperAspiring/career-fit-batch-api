package kr.dartbatch.collector;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Function;
import tools.jackson.core.JacksonException;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.*;
import static kr.dartbatch.collector.DartFailure.require;
import static kr.dartbatch.collector.OpenDartClient.JSON;

/** One trusted, private directory on a single host. No distributed locking or database writes. */
final class LocalCollectionStore {
    private final Path root;
    private final Path snapshot;

    LocalCollectionStore(Path root) {
        this.root = root;
        this.snapshot = root.resolve("state.json");
    }

    <T> T locked(Function<CollectionHistory, T> work) {
        try {
            Files.createDirectories(root);
            require(Files.isDirectory(root, NOFOLLOW_LINKS), "INVALID_STORAGE");
            try (var channel = FileChannel.open(root.resolve(".collection.lock"), CREATE, WRITE, NOFOLLOW_LINKS);
                 var lock = channel.tryLock()) {
                require(lock != null, "BUSY");
                var history = Files.notExists(snapshot, NOFOLLOW_LINKS) ? new CollectionHistory() : load();
                return work.apply(history);
            }
        } catch (OverlappingFileLockException ex) {
            throw new DartFailure("BUSY");
        } catch (IOException ex) {
            throw new DartFailure("STORAGE_OPEN");
        }
    }

    private CollectionHistory load() throws IOException {
        try {
            require(Files.isRegularFile(snapshot, NOFOLLOW_LINKS), "INVALID_STATE");
            var node = JSON.readTree(Files.readAllBytes(snapshot));
            require(node != null && node.path("format").isInt() && node.get("format").intValue() == 1
                    && node.path("reports").isObject() && node.path("batches").isObject(), "INVALID_STATE");
            return JSON.treeToValue(node, CollectionHistory.class);
        } catch (JacksonException ex) {
            throw new DartFailure("INVALID_STATE");
        }
    }

    void save(CollectionHistory history) {
        write(snapshot, JSON.writeValueAsBytes(history));
    }

    void preserve(OpenDartClient.Document doc) {
        var path = object(doc.archiveHash());
        if (!Files.notExists(path, NOFOLLOW_LINKS)) verify(doc.archiveHash());
        else write(path, doc.zip());
    }

    void verifyReceipt(CollectionHistory.Item item) {
        byte[] zip = verify(item.archiveHash);
        var document = OpenDartClient.inspect(zip, item.notice.receipt());
        require(document.contentHash().equals(item.contentHash), "DAMAGED_OBJECT");
    }

    private byte[] verify(String hash) {
        Path path = object(hash);
        try {
            require(Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) <= DartTransport.Endpoint.DOCUMENT.maximum,
                    "DAMAGED_OBJECT");
            byte[] bytes = Files.readAllBytes(path);
            require(hash.equals(DartArchive.hash(bytes)), "DAMAGED_OBJECT");
            return bytes;
        } catch (IOException ex) {
            throw new DartFailure("STORAGE_READ");
        }
    }

    private Path object(String hash) {
        require(hash != null && hash.matches("[0-9a-f]{64}"), "INVALID_HASH");
        return root.resolve(hash + ".zip");
    }

    private static void replaceAtomically(Path tmp, Path path) throws IOException {
        for (int attempt = 1; ; attempt++) {
            try {
                Files.move(tmp, path, ATOMIC_MOVE, REPLACE_EXISTING);
                return;
            } catch (java.nio.file.AccessDeniedException denied) {
                // Windows readers may briefly prevent replacement. Never fall back to a copy.
                if (attempt == 4) throw denied;
                try {
                    Thread.sleep(attempt * 30L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new DartFailure("INTERRUPTED");
                }
            }
        }
    }

    private void write(Path path, byte[] bytes) {
        try {
            var tmp = Files.createTempFile(root, ".write-", ".part");
            try {
                try (var file = FileChannel.open(tmp, WRITE)) {
                    var body = ByteBuffer.wrap(bytes);
                    while (body.hasRemaining()) file.write(body);
                    file.force(true);
                }
                replaceAtomically(tmp, path);
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException ex) {
            throw new DartFailure("STORAGE_WRITE");
        }
    }
}
