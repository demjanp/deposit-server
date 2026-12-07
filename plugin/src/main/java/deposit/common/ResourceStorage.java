package deposit.common;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.List;

/** Completed immutable content only. Deposit owns identity, authority and retention. */
public interface ResourceStorage extends AutoCloseable {
    record Content(String resourceId, String storedFilename, long bytes, String checksum) {}
    record ImportFile(Content content, Path source) {}
    /** Copy guarded input and verify the published content before returning. Keep the recovery source. */
    void publish(Content content, Path stagedFile) throws IOException;
    /** Publish fresh bulk-import content without a Deposit hash pass or explicit file flush. */
    void publishImported(Content content, Path stagedFile) throws IOException;
    /** Publish reserved, independent resource identities while retaining the caller's ownership. */
    void publishImportedBatch(List<ImportFile> files, Runnable checkpoint) throws IOException;
    /** Assert that the private publication workspace no longer owns payload copies. */
    void assertWorkClean() throws IOException;
    void verify(Content content) throws IOException;
    /** Borrow the payload path under the resource lock for an archive writer that verifies the bytes it copies. */
    Path archiveSource(Content content) throws IOException;
    InputStream open(Content content, long offset, long length) throws IOException;
    /** Return a single bounded range after verifying its stored bytes. */
    byte[] readChunk(Content content, long offset, int length) throws IOException;
    boolean exists(String resourceId) throws IOException;
    /** Discovery does not create application identity or confer access. */
    List<Content> discover() throws IOException;
    long physicalBytes(String resourceId) throws IOException;
    /** Idempotent complete-object deletion, called only after Deposit authorizes pruning. */
    void purge(String resourceId) throws IOException;
    void recoverWork() throws IOException;
    @Override void close();
}
