package deposit.service;

import deposit.common.OperationalStore;
import deposit.common.RequestContext;
import deposit.repository.ImportResultStore;
import deposit.repository.ImportResultStore.CompactCollection;
import deposit.repository.ImportResultStore.CompactPair;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Writes one copy of each clone mapping used by the typed and advertised views. */
final class CompactCloneResult {
    private static final int MAX_FLAT_ENTRIES=500_000;
    private static final int BATCH_ENTRIES=32_768;

    record Reference(String collection,long count) {}
    private record Flat(String target,long position) {}
    private record Mapping(String id,Map<?,?> data) {}

    private final RequestContext context;
    private final ImportResultStore results;
    private final String resultId;
    private final OperationalStore.ResultTiming timing;
    private final List<CompactPair> batch=new ArrayList<>(BATCH_ENTRIES);

    CompactCloneResult(RequestContext context,ImportResultStore results,String resultId) {
        this.context=context;
        this.results=results;
        this.resultId=resultId;
        timing=Boolean.getBoolean("deposit.clone.timing")?new OperationalStore.ResultTiming():null;
    }

    Map<String,Object> store(Map<String,Object> original) {
        long started=System.nanoTime();
        if(!(original.get("mapping") instanceof Map<?,?> flat)
                ||!(original.get("resourceMapping") instanceof Map<?,?> resources)
                ||!(original.get("identityMappings") instanceof Map<?,?> typed)
                ||flat.size()>MAX_FLAT_ENTRIES||!isUuidMapping(flat)||!isUuidMapping(resources))return original;
        for(var value:typed.values()) {
            if(!(value instanceof Map<?,?> map)||!isUuidMapping(map))return original;
        }

        // Preserve the actual flat iteration order, entries absent from the typed views,
        // and the selected target if a source ID occurs in multiple categories.
        var flatOrder=new LinkedHashMap<String,Flat>();
        long position=0;
        for(var pair:flat.entrySet())
            flatOrder.put((String)pair.getKey(),new Flat((String)pair.getValue(),position++));

        var collections=new ArrayList<CompactCollection>();
        var physical=new ArrayList<Mapping>();
        String flatId=collection(collections,"mapping",flat.size(),null,true);
        var descriptors=new LinkedHashMap<String,Object>();
        String resourceBacking=null;
        for(var kind:typed.entrySet()) {
            String name=(String)kind.getKey();
            var map=(Map<?,?>)kind.getValue();
            String id=collection(collections,null,map.size(),null,false);
            descriptors.put(name,new Reference(id,map.size()));
            physical.add(new Mapping(id,map));
            if(map==resources)resourceBacking=id;
        }
        String resourceId=collection(collections,"resourceMapping",resources.size(),resourceBacking,true);
        if(resourceBacking==null)physical.add(new Mapping(resourceId,resources));
        results.createCompactCollections(resultId,collections);

        for(var mapping:physical)writeMapping(mapping,flatOrder);
        // Keep the remaining flat entries in this collection too, at their original positions.
        for(var pair:flatOrder.entrySet()) {
            var entry=pair.getValue();
            append(flatId,entry.position(),pair.getKey(),entry.target(),entry.position());
        }
        flush();
        if(timing!=null) {
            ImportService.recordCloneTiming(context,"compact-receipt",started);
            System.out.printf("Deposit compact receipt operation=%s %s%n",context.operationId,timing.report());
        }

        var remaining=new LinkedHashMap<>(original);
        remaining.remove("mapping");
        remaining.remove("resourceMapping");
        remaining.put("identityMappings",descriptors);
        return remaining;
    }

    private void writeMapping(Mapping mapping,Map<String,Flat> flatOrder) {
        long position=0;
        for(var pair:mapping.data().entrySet()) {
            String source=(String)pair.getKey(),target=(String)pair.getValue();
            Flat flat=flatOrder.get(source);
            Long flatPosition=null;
            if(flat!=null&&flat.target().equals(target)) {
                flatPosition=flat.position();
                flatOrder.remove(source);
            }
            append(mapping.id(),position++,source,target,flatPosition);
        }
    }

    private static String collection(List<CompactCollection> collections,String name,long count,String alias,
            boolean advertised) {
        String id=UUID.randomUUID().toString();
        String backing=alias!=null?alias:(name==null||!name.equals("mapping")?id:null);
        collections.add(new CompactCollection(id,name==null?id:name,count,advertised,backing));
        return id;
    }

    private boolean isUuidMapping(Map<?,?> map) {
        for(var entry:map.entrySet()) {
            context.state.kernel.assertOpen();
            if(!(entry.getKey() instanceof String key)||!(entry.getValue() instanceof String value)
                    ||ImportResultStore.compactId(key)==null||ImportResultStore.compactId(value)==null)return false;
        }
        return true;
    }

    private void append(String id,long position,String source,String target,Long flatPosition) {
        context.state.kernel.assertOpen();
        batch.add(new CompactPair(id,position,ImportResultStore.compactId(source),ImportResultStore.compactId(target),flatPosition));
        if(batch.size()==BATCH_ENTRIES)flush();
    }

    private void flush() {
        if(batch.isEmpty())return;
        results.appendCompact(resultId,batch,timing);
        batch.clear();
    }
}
