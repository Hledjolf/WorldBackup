package worldbackup.core;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Consistent copies of folders the running game keeps open (a chunk database), made by the game itself. A
 * snapshot reads each such folder from its copy, under the folder's own name, and never the open one: file by
 * file, a database that's being written to comes out torn. Close it when the snapshot is written; that deletes
 * the copies.
 *
 * <p>The copies go in {@link #DIR} under the world's root, on the same drive, so a database can make them with
 * hard links instead of copying.
 */
public final class LiveFiles implements AutoCloseable {
    /** Under the root; never part of a snapshot. */
    public static final String DIR = ".wb-live";
    /** Nothing is held open: every file is read where it is. */
    public static final LiveFiles NONE = new LiveFiles(null, Map.of());

    private final Path scratch;
    private final Map<String, Path> folders;

    private LiveFiles(Path scratch, Map<String, Path> folders) {
        this.scratch = scratch;
        this.folders = folders;
    }

    /** One folder, '/'-separated from the root, and its copy; {@code scratch} is deleted on close. */
    public static LiveFiles of(String folder, Path copy, Path scratch) {
        Map<String, Path> m = new LinkedHashMap<>();
        m.put(folder, copy);
        return new LiveFiles(scratch, Collections.unmodifiableMap(m));
    }

    /** Folder (from the root, no trailing '/') to its copy. */
    public Map<String, Path> folders() {
        return folders;
    }

    /** True when {@code rel} is in a folder that's read from its copy. */
    boolean covers(String rel) {
        for (String f : folders.keySet()) {
            if (rel.startsWith(f + "/")) return true;
        }
        return false;
    }

    /** Where to read {@code rel} from. */
    Path resolve(Path root, String rel) {
        for (Map.Entry<String, Path> e : folders.entrySet()) {
            if (rel.startsWith(e.getKey() + "/")) return e.getValue().resolve(rel.substring(e.getKey().length() + 1));
        }
        return root.resolve(rel);
    }

    /** Deletes the copies. What can't be deleted now is deleted at the next start. */
    @Override
    public void close() {
        if (scratch != null) deleteQuietly(scratch);
    }

    /** Deletes what a crash left behind. Only when no snapshot is running. */
    public static void cleanUp(Path root) {
        deleteQuietly(root.resolve(DIR));
    }

    private static void deleteQuietly(Path dir) {
        if (!Files.isDirectory(dir)) return;
        try {
            Files.walkFileTree(dir, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult visitFile(Path p, BasicFileAttributes a) {
                    delete(p);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path p, IOException e) {
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path p, IOException e) {
                    delete(p);
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            // left for the next start
        }
    }

    private static void delete(Path p) {
        try {
            Files.deleteIfExists(p);
        } catch (IOException e) {
            // left for the next start
        }
    }
}
