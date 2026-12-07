package deposit.common;

import deposit.repository.OperationRepository.Attempt;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.RejectedExecutionException;
import org.neo4j.kernel.impl.coreapi.InternalTransaction;

/** Incomplete staging belongs to its original Bolt connection and session. */
public final class UploadBinding {
    private UploadBinding() {}

    record Writer(String actor, String session, String connection, Archive archive) {}

    /** The caller holds the stage lock. A pending writer owns the channel and buffer until it completes. */
    public static final class Archive {
        public final Long length;
        public FileChannel channel;
        private ByteBuffer buffer;
        private CompletableFuture<Void> pending;
        private long accepted;
        private long batches;
        private long waitNanos;
        private long writeNanos;
        private long accountingNanos;
        private static final boolean TIMING = Boolean.getBoolean("deposit.exchange.upload.timing");

        public Archive(Long length) {
            this.length = length;
        }

        public void close() throws IOException {
            // Cleanup can discard provisional bytes, but must wait before closing or deleting the file.
            if (pending != null) {
                pending.handle((result, failure) -> null).join();
                pending = null;
            }
            buffer = null;
            if (channel != null) {
                try { channel.close(); }
                finally { channel = null; }
            }
        }

        public long accepted() { return accepted; }

        public void awaitWrite() throws IOException {
            if (pending == null) return;
            try {
                pending.join();
                pending = null;
            } catch (CompletionException failure) {
                if (failure.getCause() instanceof UncheckedIOException io) throw io.getCause();
                throw failure;
            }
        }

        public void queue(StorageManager storage, StorageAdmission.Reservation owner, byte[] bytes) throws IOException {
            // The procedure receives a Java byte array. Its ownership passes to this task.
            long started = TIMING ? System.nanoTime() : 0;
            try {
                pending = CompletableFuture.runAsync(() -> {
                    try {
                        long writing = TIMING ? System.nanoTime() : 0;
                        append(bytes);
                        long written = TIMING ? System.nanoTime() : 0;
                        storage.admission.materialized(owner, storage.files.root, bytes.length);
                        if (TIMING) {
                            writeNanos += written - writing;
                            accountingNanos += System.nanoTime() - written;
                        }
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                }, storage.exchangeWrites());
            } catch (RejectedExecutionException failure) {
                throw new IOException("Exchange staging writer stopped", failure);
            }
            accepted += bytes.length;
            if (TIMING) {
                batches++;
                waitNanos += System.nanoTime() - started;
            }
        }

        public void awaitBatchSlot() throws IOException {
            long started = TIMING ? System.nanoTime() : 0;
            awaitWrite();
            if (TIMING) waitNanos += System.nanoTime() - started;
        }

        public void reportTiming(String stage, long drainNanos, long validationNanos, long flushNanos) {
            if (TIMING) System.out.printf(java.util.Locale.ROOT,
                "Deposit ZIP upload stage=%s bytes=%d batches=%d waitMs=%.3f writeMs=%.3f accountingMs=%.3f drainMs=%.3f validationMs=%.3f flushMs=%.3f%n",
                stage, accepted, batches, waitNanos / 1e6, writeNanos / 1e6, accountingNanos / 1e6,
                drainNanos / 1e6, validationNanos / 1e6, flushNanos / 1e6);
        }

        public void append(byte[] bytes) throws IOException {
            if (buffer == null) buffer = ByteBuffer.allocateDirect(1024 * 1024);
            for (int offset = 0; offset < bytes.length;) {
                buffer.clear();
                int count = Math.min(buffer.remaining(), bytes.length - offset);
                buffer.put(bytes, offset, count).flip();
                while (buffer.hasRemaining()) channel.write(buffer);
                offset += count;
            }
        }
    }

    public static void bindStaging(RequestContext context, String id) {
        bindStaging(context, id, null);
    }

    public static void bindStaging(RequestContext context, String id, Archive archive) {
        if (!context.state.operationClaimed) return;
        var writer = new Writer(context.actorId, context.state.tokenHash, connection(context), archive);
        context.server.stagingWriters.put(id, writer);
        var committed = new boolean[1];
        context.state.afterCommit.add(() -> committed[0] = true);
        context.state.release.add(() -> {
            if (!committed[0]) context.server.stagingWriters.remove(id, writer);
        });
    }

    public static void requireUpload(RequestContext context, String id, boolean bound) {
        if (!context.publicCall || context.operationId == null && !"deposit.action.begin".equals(context.procedure)) return;
        if (!bound || !stagingOwnedBy(context, id, context.state.tokenHash, context.actorId))
            context.fail("UPLOAD_FENCED", "Upload writer is unavailable. Begin a new upload at offset zero");
    }

    public static boolean stagingOwnedBy(RequestContext context,String id) {
        return stagingOwnedBy(context,id,context.state.tokenHash,context.actorId);
    }

    public static boolean stagingAbandoned(ServerContext server,String id,boolean bound) {
        var writer=server.stagingWriters.get(id);
        return bound && (writer==null || !live(server,writer));
    }

    public static void forgetStaging(ServerContext server,String id) {
        var writer = server.stagingWriters.remove(id);
        if (writer != null && writer.archive() != null) {
            try { writer.archive().close(); }
            catch (IOException failure) { server.storage.diagnostic = "Exchange upload file close failed"; }
        }
    }

    public static Archive archive(ServerContext server, String id) {
        var writer = server.stagingWriters.get(id);
        return writer == null ? null : writer.archive();
    }

    private static boolean stagingOwnedBy(RequestContext context, String id, String session, String actor) {
        var writer = context.server.stagingWriters.get(id);
        return writer != null && actor.equals(writer.actor()) && session.equals(writer.session())
            && Objects.equals(connection(context), writer.connection()) && live(context.server, writer);
    }

    private static boolean live(ServerContext server, Writer writer) {
        return server.sessionLive(writer.session()) && server.connectionLive(writer.connection());
    }

    static boolean abandonedUpload(ServerContext server,String id,boolean bound) {
        if(stagingAbandoned(server,id,bound))return true;
        return server.storage.operations.uploadAttempts(id).stream().anyMatch(attempt->failedStep(server,attempt));
    }

    static boolean validContinuation(RequestContext c,String hash,String actor) {
        if(c.uploadContinuation==null)return false;
        var stage = c.server.storage.exchange.stage(c.uploadContinuation);
        if (stage != null && "uploading".equals(stage.state())
                && stagingOwnedBy(c, c.uploadContinuation, hash, actor)) return true;
        var transfer=c.server.storage.transfers.transfer(c.uploadContinuation);
        return transfer!=null&&"uploading".equals(transfer.state())
            &&stagingOwnedBy(c,c.uploadContinuation,hash,actor);
    }

    static boolean hasLiveWriter(RequestContext c,String hash) {
        for(var entry:c.server.stagingWriters.entrySet()) {
            var writer=entry.getValue();
            if(!hash.equals(writer.session())||!live(c.server,writer))continue;
            var stage=c.server.storage.exchange.stage(entry.getKey());
            if(stage!=null&&"uploading".equals(stage.state()))return true;
            var transfer=c.server.storage.transfers.transfer(entry.getKey());
            if(transfer!=null&&"uploading".equals(transfer.state()))return true;
        }
        return false;
    }

    public static boolean failedStep(ServerContext server,Attempt attempt) {
        return switch(attempt.state()) {
            case "FAILED_ROLLED_BACK","CANCELLED_ROLLED_BACK","CANCEL_REQUESTED" -> true;
            case "REGISTERED" -> server.sessionTime()>=attempt.claimDeadline();
            default -> false;
        };
    }

    private static String connection(RequestContext context) {
        return ((InternalTransaction)context.tx).clientInfo().connectionId();
    }
}
