package deposit.common;

import java.io.IOException;
import java.nio.file.*;
import java.sql.DriverManager;
import org.neo4j.io.fs.DefaultFileSystemAbstraction;
import org.neo4j.io.layout.DatabaseLayout;
import org.neo4j.io.pagecache.context.CursorContext;
import org.neo4j.io.pagecache.impl.muninn.StandalonePageCacheFactory;
import org.neo4j.kernel.impl.scheduler.JobSchedulerFactory;
import org.neo4j.kernel.internal.locker.DatabaseLocker;
import org.neo4j.storageengine.api.StoreId;

/** Offline check before attaching existing managed data to a new installation.
 * Use the pinned engine metadata reader and the same binding as live startup. */
public final class CheckDataRoot {
    public static void main(String[] args) throws Exception {
        Path root=Path.of(args[0]);
        var layout=DatabaseLayout.ofFlat(root.resolve("data/databases/neo4j"));
        Path operational=root.resolve("resources/operational/operational.sqlite");
        if(!Files.isRegularFile(layout.databaseLockFile())||!Files.isRegularFile(operational))
            throw new IOException("Incomplete Deposit data root");
        try(var fs=new DefaultFileSystemAbstraction();var lock=new DatabaseLocker(fs,layout)) {
            lock.checkLock();
            try(var jobs=JobSchedulerFactory.createInitialisedScheduler();
                var cache=StandalonePageCacheFactory.createPageCache(fs,jobs);
                var sql=DriverManager.getConnection("jdbc:sqlite:"+operational.toUri()+"?mode=ro&immutable=1")) {
                var store=StoreId.retrieveFromStore(fs,layout,cache,CursorContext.NULL_CONTEXT);
                if(store==null||store.equals(StoreId.UNKNOWN))throw new IOException("Missing Neo4j store identity");
                OperationalStore.verifyBinding(sql,store);
            }
        }
    }
}
