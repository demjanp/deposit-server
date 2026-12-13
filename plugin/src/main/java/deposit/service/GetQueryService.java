package deposit.service;

import deposit.common.*;
import deposit.common.Results.*;
import deposit.repository.GetQueryRepository;
import deposit.service.query.*;
import deposit.service.query.QueryExecution.Row;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.stream.*;
import org.neo4j.graphdb.Node;

/** Authenticated, revision-bound query lifetime; repository owns the graph cursor. */
public final class GetQueryService extends BaseService {
    private static final long PREVIOUS_DEFAULT_MAX_HOPS=3L;
    private static final ForkJoinPool GEOMETRY_WORKERS =
        new ForkJoinPool(Math.min(Runtime.getRuntime().availableProcessors(),8));
    private static final ScheduledThreadPoolExecutor DEADLINES;
    static {DEADLINES=new ScheduledThreadPoolExecutor(1,r->{Thread t=new Thread(r,"deposit-query-deadlines");t.setDaemon(true);return t;});DEADLINES.setRemoveOnCancelPolicy(true);}
    private long started, timeoutNanos;
    private final AtomicBoolean expired=new AtomicBoolean();
    private ScheduledFuture<?> timer;
    private QueryTranslator.QueryPlan plan;
    private GetQueryRepository repository;

    public GetQueryService(RequestContext c){super(c);}

    private void checkLive() {
        if(expired.get()||(timeoutNanos>0&&System.nanoTime()-started>=timeoutNanos))c.fail("LIMIT_EXCEEDED","Query timeout exceeded");
        c.state.kernel.assertOpen();
    }
    private void checkQueryRevision() {
        checkLive();
        if(currentReadRevision("viewer")!=c.revision)c.fail("REVISION_CONFLICT","Revision changed during query");
    }
    private void startRead(Map<String,Object> request,boolean page,Long pinnedRevision) {
        fields(request,page?new String[]{"query","parameters","maxHops","timeoutMs","pageSize","cursor"}:
            new String[]{"query","parameters","maxHops","timeoutMs"});
        readContext();
        pinReadScope("viewer",pinnedRevision);
        if(pinnedRevision!=null&&(pinnedRevision!=c.revision||currentReadRevision("viewer")!=pinnedRevision))
            c.fail("REVISION_CONFLICT","Revision changed during query export");
    }
    private void prepare(Map<String,Object> request) {
        long timeout=integer(request.getOrDefault("timeoutMs",0L));
        Long hops=request.containsKey("maxHops")?integer(request.get("maxHops")):null;
        if(timeout<0||hops!=null&&(hops<1||hops>Integer.MAX_VALUE))c.fail("VALIDATION_FAILED","Invalid timeoutMs or automatic maxHops");
        started=System.nanoTime();
        timeoutNanos=TimeUnit.MILLISECONDS.toNanos(timeout);
        if(timeout>0)timer=DEADLINES.schedule(()->{expired.set(true);c.tx.terminate();},timeout,TimeUnit.MILLISECONDS);
        try {
            repository=new GetQueryRepository(c);
            var parsed=QueryParser.parse(string(request.get("query")),this::checkLive);
            plan=QueryTranslator.translateToCypher(parsed,c.namespaceId,hops==null?null:hops.intValue(),repository::schema,
                ids->repository.schemas(ids,this::checkLive),()->repository.classGraph(this::checkLive),
                request.containsKey("parameters")?ValueCodec.map(request.get("parameters")):Map.of(),this::checkLive);
            checkLive();
        } catch(RuntimeException failure) {
            cancelTimer();
            if(expired.get())c.fail("LIMIT_EXCEEDED","Query timeout exceeded");
            throw failure;
        }
    }
    private void cancelTimer() {
        if(timer!=null)timer.cancel(false);
    }

    private Stream<Row> execute(long offset,List<?> after,boolean deferGeometry) {
        String root=after==null?null:(String)after.getFirst();
        var bindings=repository.execute(plan.executionPlan(root),this::checkLive,deferGeometry);
        // The root range retains the boundary root so a page can end inside its combinations.
        if(after!=null)bindings=bindings.dropWhile(binding->!binding.ids().equals(after)).skip(1);
        return new QueryExecution(plan,this::checkLive).execute(bindings,after==null?offset:0);
    }
    private Map<String,Object> values(Row row,boolean portable) {
        var data=new LinkedHashMap<String,Object>();
        for(int i=0;i<row.cells().size();i++) {
            checkLive();
            Object value=row.cells().get(i).value();
            data.put(plan.projections.get(i).name(),portable&&value instanceof Node node?repository.portable(node):value);
        }
        return data;
    }
    private Map<String,Object> presence(Row row) {
        var presence=new LinkedHashMap<String,Object>();
        for(int i=0;i<row.cells().size();i++) {
            checkLive();
            presence.put(plan.projections.get(i).name(),row.cells().get(i).present());
        }
        return presence;
    }

    // Row IDs follow the same binding order as the repository execution plan.
    // DISTINCT can retain an arbitrary representative unless the Object itself is a key.
    private Map<String,Integer> targetBindings() {
        var indices=new HashMap<String,Integer>();
        for(String binding:plan.bindings.keySet())indices.put(binding,indices.size());
        if(plan.aggregate||plan.collect)indices.clear();
        else if(plan.parsed.distinct()) {
            var objects=new HashSet<String>();
            for(var p:plan.projections)if(p.field()==null)objects.add(p.binding());
            indices.keySet().retainAll(objects);
        }
        return indices;
    }
    private Map<String,Object> targets(Row row,Map<String,Integer> bindings) {
        var targets=new LinkedHashMap<String,Object>();
        for(int i=0;i<plan.projections.size();i++) {
            checkLive();
            var p=plan.projections.get(i);
            Integer index=row.cells().get(i).applicable()?bindings.get(p.binding()):null;
            String id=index==null?null:row.ids().get(index);
            targets.put(p.name(),id==null?null:Json.map("objectId",id,"descriptor",p.field()==null?null:p.field().name()));
        }
        return targets;
    }

    private void normalizeGeometries(List<Map<String,Object>> values,List<String> columns) {
        if(values.isEmpty())return;
        if(values.size()<16||GEOMETRY_WORKERS.getParallelism()==1) {
            for(var row:values) {
                checkLive();
                for(String column:columns)row.computeIfPresent(column,(key,value)->GeometryCodec.normalize(value));
            }
            return;
        }
        // Workers receive detached values only. The caller retains the transaction and deadline.
        var cancelled=new AtomicBoolean();
        var task=GEOMETRY_WORKERS.submit(()->values.parallelStream().forEach(row->{
            for(String column:columns) {
                if(cancelled.get())return;
                row.computeIfPresent(column,(key,value)->GeometryCodec.normalize(value));
            }
        }));
        try {
            while(true) {
                checkLive();
                try {task.get(25,TimeUnit.MILLISECONDS);return;}
                catch(TimeoutException pending) { /* Check the query again while workers finish. */ }
            }
        } catch(InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            c.fail("LIMIT_EXCEEDED","Query interrupted");
        } catch(ExecutionException failure) {
            if(failure.getCause() instanceof RuntimeException runtime)throw runtime;
            if(failure.getCause() instanceof Error error)throw error;
            throw new IllegalStateException(failure.getCause());
        } finally {
            cancelled.set(true);
            task.cancel(false);
        }
    }
    public Stream<QueryRowResult> getQuery(Map<String,Object> request){return getQuery(request,null);}
    Stream<QueryRowResult> getQuery(Map<String,Object> request,Long pinnedRevision) {
        startRead(request,false,pinnedRevision);
        prepare(request);
        try {
            var source=execute(0,null,false);
            var iterator=source.iterator();
            return StreamSupport.stream(new Spliterators.AbstractSpliterator<QueryRowResult>(Long.MAX_VALUE,Spliterator.ORDERED){
                @Override public boolean tryAdvance(Consumer<? super QueryRowResult> consumer) {
                    try {
                        checkQueryRevision();
                        if(!iterator.hasNext()) {checkQueryRevision();return false;}
                        var row=iterator.next();
                        consumer.accept(new QueryRowResult(values(row,false),plan.columns(),presence(row),c.meta()));
                        checkQueryRevision();
                        return true;
                    } catch(RuntimeException failure) {
                        if(expired.get())c.fail("LIMIT_EXCEEDED","Query timeout exceeded");
                        throw failure;
                    }
                }
            },false).onClose(()->{
                try {source.close();checkQueryRevision();}
                finally {cancelTimer();}
            });
        } catch(RuntimeException failure) {
            cancelTimer();
            if(expired.get())c.fail("LIMIT_EXCEEDED","Query timeout exceeded");
            throw failure;
        }
    }
    private static boolean matchesQueryCursor(Map<String,Object> query,Map<String,Object> cursor,boolean allowPreviousTimeout) {
        Object hash=cursor.get("hash");
        if(Json.hash(Json.write(query)).equals(hash))return true;
        if(!allowPreviousTimeout||!cursor.containsKey("expires"))return false;
        var previous=new LinkedHashMap<>(query);
        previous.put("timeoutMs",30_000L);
        return Json.hash(Json.write(previous)).equals(hash);
    }
    public DataRow getQueryPage(Map<String,Object> request){return getQueryPage(request,null);}
    DataRow getQueryPage(Map<String,Object> request,Long pinnedRevision) {
        startRead(request,true,pinnedRevision);
        long size=integer(request.getOrDefault("pageSize",200L));
        if(size<1||size>1000)c.fail("LIMIT_EXCEEDED","pageSize must be between 1 and 1000");
        var logical=Json.map("parameters",Map.of(),"timeoutMs",0L);
        logical.putAll(request);
        logical.remove("pageSize");
        logical.remove("cursor");
        long offset=0;
        List<?> after=null;
        if(request.containsKey("cursor")) {
            var cursor=CursorCodec.decode(c,string(request.get("cursor")));
            if(!c.namespaceId.equals(cursor.get("scope")))c.fail("SCOPE_MISMATCH","Cursor belongs to another Namespace");
            if(!c.actorId.equals(cursor.get("actor")))c.fail("VALIDATION_FAILED","Cursor belongs to another actor");
            if(((Number)cursor.get("revision")).longValue()!=c.revision)c.fail("REVISION_CONFLICT","Cursor revision changed");
            boolean allowPreviousTimeout=!request.containsKey("timeoutMs");
            if(!matchesQueryCursor(logical,cursor,allowPreviousTimeout)) {
                if(request.containsKey("maxHops"))
                    c.fail("VALIDATION_FAILED","Cursor does not match query");
                // Continue older pages with the hop bound used to compute their offset.
                logical.put("maxHops",DEFAULT_MAX_HOPS);
                if(!matchesQueryCursor(logical,cursor,allowPreviousTimeout))logical.put("maxHops",PREVIOUS_DEFAULT_MAX_HOPS);
                if(!matchesQueryCursor(logical,cursor,allowPreviousTimeout))
                    c.fail("VALIDATION_FAILED","Cursor does not match query");
            }
            offset=((Number)cursor.get("offset")).longValue();
            if(offset<0)c.fail("VALIDATION_FAILED","Invalid cursor offset");
            if(cursor.get("after") instanceof List<?> ids)after=ids;
        }
        String hash=Json.hash(Json.write(logical));
        prepare(logical);
        try {
            if(!plan.canResumeByBinding())after=null;
            var bindings=targetBindings();
            var geometryColumns=plan.deferredGeometryColumns();
            var rows=new ArrayList<Map<String,Object>>();
            var geometryRows=new ArrayList<Map<String,Object>>();
            List<String> lastBinding=null;
            boolean more;
            try(var stream=execute(offset,after,!geometryColumns.isEmpty())) {
                var iterator=stream.iterator();
                while(rows.size()<size&&iterator.hasNext()) {
                    var row=iterator.next();
                    var values=values(row,true);
                    rows.add(Json.map("values",values,"presence",presence(row),"targets",targets(row,bindings)));
                    if(!geometryColumns.isEmpty())geometryRows.add(values);
                    lastBinding=row.ids();
                }
                more=iterator.hasNext();
            }
            normalizeGeometries(geometryRows,geometryColumns);
            var meta=c.meta();
            if(more) {
                var cursor=Json.map("scope",c.namespaceId,"actor",c.actorId,"hash",hash,
                    "revision",c.revision,"offset",offset+rows.size());
                if(plan.canResumeByBinding())cursor.put("after",lastBinding);
                meta.put("nextCursor",CursorCodec.encode(c,cursor));
            }
            var data=Json.map("columns",plan.columns(),"rows",rows,"revision",c.revision);
            checkQueryRevision();
            return new DataRow(data,meta);
        } catch(RuntimeException failure) {
            if(expired.get())c.fail("LIMIT_EXCEEDED","Query timeout exceeded");
            throw failure;
        } finally {
            cancelTimer();
        }
    }
}
