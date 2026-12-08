package deposit.repository;

import deposit.common.Json;
import deposit.repository.ImportResultStore.Entry;
import deposit.repository.ImportResultStore.CompactCollection;
import deposit.repository.ImportResultStore.CompactPair;
import java.nio.ByteBuffer;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Compact backing rows for the existing clone receipt collections. */
final class CloneResultStore {
    record View(String backing) {}

    static void initialize(Statement sql) throws SQLException {
        sql.execute("""
            CREATE TABLE import_clone_views (
                result_id TEXT NOT NULL, collection_id TEXT NOT NULL, backing TEXT,
                PRIMARY KEY (result_id,collection_id),
                FOREIGN KEY (result_id,collection_id) REFERENCES import_result_collections(result_id,id) ON DELETE CASCADE
            ) STRICT, WITHOUT ROWID
            """);
        sql.execute("""
            CREATE TABLE import_clone_pairs (
                result_id TEXT NOT NULL, collection_id TEXT NOT NULL, position INTEGER NOT NULL,
                source BLOB NOT NULL CHECK(length(source)=16), target BLOB NOT NULL CHECK(length(target)=16),
                flat_position INTEGER,
                PRIMARY KEY (result_id,collection_id,position),
                FOREIGN KEY (result_id,collection_id) REFERENCES import_result_collections(result_id,id) ON DELETE CASCADE
            ) STRICT, WITHOUT ROWID
            """);
        sql.execute("CREATE UNIQUE INDEX import_clone_source ON import_clone_pairs(result_id,collection_id,source)");
        sql.execute("CREATE UNIQUE INDEX import_clone_flat_position ON import_clone_pairs(result_id,flat_position) WHERE flat_position IS NOT NULL");
        sql.execute("CREATE UNIQUE INDEX import_clone_flat_source ON import_clone_pairs(result_id,source) WHERE flat_position IS NOT NULL");
    }

    static void createCollections(Connection db, String result, List<CompactCollection> collections) throws SQLException {
        try(var metadata=db.prepareStatement("""
                INSERT INTO import_result_collections VALUES (?,?,?,'mapping',?,?)
                """);
            var view=db.prepareStatement("INSERT INTO import_clone_views VALUES (?,?,?)")) {
            for(var item:collections) {
                metadata.setString(1,result);
                metadata.setString(2,item.id());
                metadata.setString(3,item.name());
                metadata.setLong(4,item.count());
                metadata.setBoolean(5,item.advertised());
                metadata.addBatch();
                view.setString(1,result);
                view.setString(2,item.id());
                view.setString(3,item.backing());
                view.addBatch();
            }
            metadata.executeBatch();
            view.executeBatch();
        }
    }

    static void append(Connection db, String result, List<CompactPair> pairs) throws SQLException {
        try(var insert=db.prepareStatement("INSERT INTO import_clone_pairs VALUES (?,?,?,?,?,?)")) {
            for(var pair:pairs) {
                insert.setString(1,result);
                insert.setString(2,pair.collection());
                insert.setLong(3,pair.position());
                insert.setBytes(4,pair.source());
                insert.setBytes(5,pair.target());
                if(pair.flatPosition()==null)insert.setNull(6,Types.INTEGER);
                else insert.setLong(6,pair.flatPosition());
                insert.addBatch();
            }
            insert.executeBatch();
        }
    }

    static View view(Connection db, String result, String collection) throws SQLException {
        try(var query=db.prepareStatement("SELECT backing FROM import_clone_views WHERE result_id=? AND collection_id=?")) {
            query.setString(1,result);
            query.setString(2,collection);
            try(var rows=query.executeQuery()) { return rows.next()?new View(rows.getString(1)):null; }
        }
    }

    static List<Entry> read(Connection db, String result, View view, long position, int limit, String key) throws SQLException {
        boolean flat=view.backing()==null;
        String ordinal=flat?"flat_position":"position";
        String relation=flat?" AND flat_position IS NOT NULL":" AND collection_id=?";
        String predicate=key==null?" AND "+ordinal+">=?":" AND source=?";
        byte[] source=key==null?null:pack(key);
        if(key!=null&&source==null)return List.of();
        String sql="SELECT "+ordinal+",source,target FROM import_clone_pairs WHERE result_id=?"+relation+predicate
            +" ORDER BY "+ordinal+" LIMIT ?";
        var entries=new ArrayList<Entry>();
        try(var query=db.prepareStatement(sql)) {
            int parameter=1;
            query.setString(parameter++,result);
            if(!flat)query.setString(parameter++,view.backing());
            if(key==null)query.setLong(parameter++,position);
            else query.setBytes(parameter++,source);
            query.setInt(parameter,limit);
            try(var rows=query.executeQuery()) {
                while(rows.next()) {
                    String from=unpack(rows.getBytes(2)),to=unpack(rows.getBytes(3));
                    entries.add(new Entry(rows.getLong(1),scalar(to),scalar(from),from,null,36));
                }
            }
        }
        return entries;
    }

    static boolean deleteBatch(Connection db, String result) throws SQLException {
        try(var delete=db.prepareStatement("""
                DELETE FROM import_clone_pairs WHERE (result_id,collection_id,position) IN (
                    SELECT result_id,collection_id,position FROM import_clone_pairs WHERE result_id=? LIMIT 256
                )
                """)) {
            delete.setString(1,result);
            return delete.executeUpdate()<256;
        }
    }

    static byte[] pack(String value) {
        if(value.length()!=36)return null;
        try {
            var id=UUID.fromString(value);
            if(!id.toString().equals(value))return null;
            return ByteBuffer.allocate(16).putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
        } catch(IllegalArgumentException invalid) { return null; }
    }

    private static String unpack(byte[] bytes) {
        var buffer=ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(),buffer.getLong()).toString();
    }

    private static String scalar(String text) {
        return Json.write(Json.map("type","scalar","value",text));
    }
}
