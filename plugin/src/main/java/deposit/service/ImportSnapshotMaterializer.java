package deposit.service;

import deposit.common.*;
import deposit.repository.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import org.neo4j.graphdb.Node;

/** Applies one validated snapshot using the caller's transaction and resource-import capability. */
final class ImportSnapshotMaterializer {
    private static final int CACHED_OBJECTS_LIMIT=131_072;
    private static final int CACHED_SCHEMA_LIMIT=4_096;
    private static final int MAX_HEAP_MAPPING_ENTRIES=1_500_000;
    private record DeclarationKey(String classId,String name) {}
    private final RequestContext c;
    private final CoreRepository repo;
    private final ResourceRepository resources;

    ImportSnapshotMaterializer(RequestContext c,CoreRepository repo,ResourceRepository resources){this.c=c;this.repo=repo;this.resources=resources;}

    Map<String,Object> apply(ExchangePackageCodec.PackageData pkg,Path archive,String namespace,Map<String,Object> classMap,Map<String,Object> objectMappings,Map<String,Object> rules){return apply(pkg,archive,namespace,classMap,objectMappings,rules,null);}

    Map<String,Object> apply(ExchangePackageCodec.PackageData pkg,Path archive,String namespace,Map<String,Object> classMap,
            Map<String,Object> objectMappings,Map<String,Object> rules,Path content) {
        applyFormScopes(pkg.graph(),namespace,objectMappings,rules);
        return materialize(pkg,archive,namespace,classMap,objectMappings,ResourceSelection.CURRENT_DESCRIPTOR_WRITES,content);
    }

    private void applyFormScopes(Map<String,Object> graph,String namespace,Map<String,Object> mappings,Map<String,Object> rules){
        Object raw=rules.get("_formRootSource");if(!(raw instanceof String source))return;
        Node root=repo.entity("Object",namespace,(String)mappings.get(source));if(root==null)c.fail("PLAN_STALE","Form root is no longer available");
        ImportWriteBudget budget=ImportWriteBudget.forRequest(c);
        for(Object field:(List<?>)rules.get("_formRootDescriptors")){Node d=repo.descriptor(root,(String)field);if(d!=null){reserveRemoval(d,budget);repo.remove(d,new ArrayList<>());}}
        var remove=new ArrayList<org.neo4j.graphdb.Relationship>();
        try(var edges=root.getRelationships(org.neo4j.graphdb.Direction.BOTH,org.neo4j.graphdb.RelationshipType.withName("RELATED_TO"))){for(var edge:edges)for(Object scopeRaw:(List<?>)rules.get("_formRootRelationships")){var scope=ValueCodec.map(scopeRaw);boolean outgoing="outgoing".equals(scope.get("direction"));if(!(outgoing?edge.getStartNode():edge.getEndNode()).equals(root))continue;Node other=outgoing?edge.getEndNode():edge.getStartNode();if(Objects.equals(scope.get("label"),edge.getProperty("label"))&&Objects.equals(scope.get("className"),repo.objectClass(other).getProperty("name"))){remove.add(edge);break;}}}
        for(var edge:remove){budget.reserveBeforeMutation(edge);repo.remove(edge,new ArrayList<>());}
    }

    private void reserveRemoval(Node node,ImportWriteBudget budget){
        budget.reserveBeforeMutation(node);var geometry=new GeometryRepository(c.tx,repo).geometry(node);
        if(geometry!=null)budget.reserveBeforeMutation(geometry);
        try(var edges=node.getRelationships()){for(var edge:edges)budget.reserveBeforeMutation(edge);}
        if(geometry!=null)try(var edges=geometry.getRelationships()){for(var edge:edges)budget.reserveBeforeMutation(edge);}
    }

Map<String,Object> materialize(ExchangePackageCodec.PackageData pkg,Path archive,String namespace,Map<String,Object> classMap,Map<String,Object> objectMappings){return materialize(pkg,archive,namespace,classMap,objectMappings,null);}

Map<String,Object> materialize(ExchangePackageCodec.PackageData pkg,Path archive,String namespace,Map<String,Object> classMap,
        Map<String,Object> objectMappings,Path content){
    return materialize(pkg,archive,namespace,classMap,objectMappings,ResourceSelection.ALL_PACKAGE_RECORDS,content);
}

private enum ResourceSelection { ALL_PACKAGE_RECORDS, CURRENT_DESCRIPTOR_WRITES }

private Map<String,Object> materialize(ExchangePackageCodec.PackageData pkg,Path archive,String namespace,Map<String,Object> classMap,Map<String,Object> objectMappings,ResourceSelection selection,Path content){
    Map<String,Object> graph=pkg.graph();ImportScratch mappings;String receiptScope=c.namespaceId==null?"server":c.namespaceId;
    var scratchBudget=ImportWriteBudget.forRequest(c,receiptScope,namespace).scratchLease();
    try{mappings=new ImportScratch(resources.files.path("staging/imports"),()->c.state.kernel.assertOpen(),scratchBudget::reserve,scratchBudget::close);}
    catch(IOException failure){throw ExceptionHandler.fail("RESOURCE_CORRUPT","Unable to create private import mapping index");}
    c.state.release.add(()->{try{mappings.close();}catch(IOException failure){c.server.storage.diagnostic="Private import mapping cleanup pending";}});
    var sourceObjects=(List<?>)graph.get("objects");
    boolean allObjectsNew=objectMappings.isEmpty();
    boolean heapMappings=content!=null&&allObjectsNew&&fitsHeapMappings(graph);
    Map<String,String> resourceRecords=allObjectsNew?Map.of():resourceRecordIndex(graph,mappings);
    Set<String> currentResourceIds;
    if(((List<?>)graph.get("resources")).isEmpty())currentResourceIds=Set.of();
    else if(selection==ResourceSelection.ALL_PACKAGE_RECORDS)currentResourceIds=allResourceIds(graph,mappings);
    else if(allObjectsNew&&sourceObjects.size()<=CACHED_OBJECTS_LIMIT
            &&((List<?>)graph.get("classes")).size()<=CACHED_SCHEMA_LIMIT
            &&((List<?>)graph.get("descriptors")).size()<=2*CACHED_OBJECTS_LIMIT)
        currentResourceIds=currentDescriptorResourceIds(graph);
    else currentResourceIds=resourcesForDescriptorWrites(graph,namespace,objectMappings,mappings,resourceRecords);
    long stagedBytes=0;
    if(content==null)for(Object raw:(List<?>)graph.get("resources")){var resource=ValueCodec.map(raw);if(currentResourceIds.contains(resource.get("id")))try{stagedBytes=Math.addExact(stagedBytes,((Number)resource.get("bytes")).longValue());}catch(ArithmeticException overflow){c.fail("LIMIT_EXCEEDED","Import resource size is not representable");}}
    StorageAdmission.Reservation admission;try{admission=c.server.storage.admission.acquire("import-apply",ImportWriteBudget.reservationOwnerId(receiptScope,namespace,c.actorId,c.operationId),c.operationId,"import-resource-materialization",Map.of(resources.files.root,stagedBytes),Json.map("phase","resource-expansion","namespaceId",namespace,"receiptScope",receiptScope,"resultNamespaceId",namespace,"actorId",c.actorId,"operationId",c.operationId,"expectedBytes",stagedBytes));}catch(StorageAdmission.StoragePressureException pressure){c.fail("LIMIT_EXCEEDED",pressure.getMessage());return Map.of();}catch(IOException failure){c.fail("RESOURCE_CORRUPT","Unable to prepare import storage admission");return Map.of();}
    boolean[] committed={false};ResourceRepository.ImportedResources[] importedOwner={null};
    c.state.afterCommit.add(()->committed[0]=true);
    boolean trackedPublication=c.state.operationClaimed;
    java.util.function.BooleanSupplier uncommittedPublication=()->{
        var owner=importedOwner[0];
        // Tracked imports already record immutable object ownership before publication.
        return !trackedPublication&&owner!=null
            &&(owner.publicationFailed()||owner.publicationStarted()&&!committed[0]);
    };
    // Register cleanup before database admission, which can fail before publication.
    c.state.release.add(()->{if(uncommittedPublication.getAsBoolean()){c.server.storage.diagnostic="Uncommitted import publication retained for startup orphan reconciliation";return;}try{c.server.storage.admission.close(admission);}catch(IOException failure){c.server.storage.diagnostic="Import storage admission cleanup pending";}});
    ImportWriteBudget writeBudget=ImportWriteBudget.forRequest(c,receiptScope,namespace);
    writeBudget.retainOnUncommittedPublication(uncommittedPublication);
    writeBudget.reserveGraph(graph,currentResourceIds);
    var imported=resources.beginImport(namespace,c.actorId,admission,
        Collections.newSetFromMap(mappings.<Boolean>orderedMap(heapMappings)),currentResourceIds.size());importedOwner[0]=imported;
    boolean overlapPublication=content!=null&&allObjectsNew&&trackedPublication
        &&currentResourceIds.size()>=128&&currentResourceIds.size()<=CACHED_OBJECTS_LIMIT;
    try(imported){
    ImportScratch.Index<String> classes=mappings.orderedMap(heapMappings),classDescriptors=mappings.orderedMap(heapMappings),
        objects=mappings.orderedMap(heapMappings),resourcesMap=mappings.orderedMap(heapMappings),geometriesMap=mappings.orderedMap(heapMappings),
        descriptors=mappings.orderedMap(heapMappings),memberships=mappings.orderedMap(heapMappings),relationships=mappings.orderedMap(heapMappings),
        classRelationships=mappings.orderedMap(heapMappings),patterns=mappings.orderedMap(heapMappings),userTools=mappings.orderedMap(heapMappings),
        mapping=mappings.orderedMap(heapMappings);
    boolean clone=selection==ResourceSelection.ALL_PACKAGE_RECORDS;
    long graphStarted=System.nanoTime();
    long createdObjects=0;
    Map<String,Node> objectNodes=sourceObjects.size()<=CACHED_OBJECTS_LIMIT?new HashMap<>():null;
    var classNodes=new HashMap<String,Node>();
    var declaredTypes=new HashMap<DeclarationKey,String>();
    java.util.function.Function<Object,Node> objectBySource=objectNodes!=null?objectNodes::get:key->{
        String targetId=objects.get(key);
        return targetId==null?null:repo.entity("Object",namespace,targetId);
    };
    for(Object raw:(List<?>)graph.get("classes")){var source=ValueCodec.map(raw);String sourceId=(String)source.get("id"),targetName=BaseService.name(classMap.getOrDefault(source.get("name"),(String)source.get("name")));Node target=repo.find("Class",Map.of("namespaceId",namespace,"name",targetName));
        if(target==null)target=repo.create("Class",namespace,c.actorId,Json.map("name",targetName,"position",source.get("position"),"order",source.getOrDefault("order",0L),"comment",source.getOrDefault("comment","")));
        for(Object rd:(List<?>)source.get("descriptors")){var d=ValueCodec.map(rd);String field=(String)d.get("name"),type=(String)d.get("type");Node existing=repo.declaration(target,field);if(existing==null)existing=repo.attach("ClassDescriptor",target,c.actorId,Json.map("name",field,"type",type,"order",d.getOrDefault("order",0L),"comment",d.getOrDefault("comment","")));else if(!type.equals(existing.getProperty("type")))c.fail("IMPORT_CONFLICT","Class declaration changed after analysis");if(d.get("id") instanceof String sourceDescriptorId){String targetDescriptorId=CoreRepository.id(existing);classDescriptors.store(sourceDescriptorId,targetDescriptorId);mapping.store(sourceDescriptorId,targetDescriptorId);}}
        if(classNodes.size()<CACHED_SCHEMA_LIMIT)classNodes.put(sourceId,target);
        String targetId=CoreRepository.id(target);classes.store(sourceId,targetId);mapping.store(sourceId,targetId);
    }
    if(clone)ImportService.recordCloneTiming(c,"graph-schema",graphStarted);
    long resourceStarted=System.nanoTime();
    try {
        if(content!=null)publishStagedResources(graph,currentResourceIds,content,imported,resourcesMap,mapping,overlapPublication);
        else if(!currentResourceIds.isEmpty())try(var zip=new ZipFile(archive.toFile())) {
        for(Object raw:(List<?>)graph.get("resources")) {
            var source=ValueCodec.map(raw);
            String sourceId=(String)source.get("id");
            if(!currentResourceIds.contains(sourceId))continue;
            String checksum=ResourceFiles.hash(source.get("sha256"));
            Path staged=resources.files.path("staging/imports/content-"+UUID.randomUUID());
            try {
                long expected=((Number)source.get("bytes")).longValue();
                extractResource(zip,checksum,staged,expected);
                c.server.storage.admission.materialized(admission,resources.files.root,expected);
                String targetId=imported.create(staged,(String)source.get("filename"),
                    (String)source.getOrDefault("mediaType","application/octet-stream"),expected,checksum,c.timestamp);
                resourcesMap.store(sourceId,targetId);
                mapping.store(sourceId,targetId);
            } finally {Files.deleteIfExists(staged);}
        }
        }
        if(overlapPublication)imported.startPublication();
        else imported.finishPublication();
    } catch(IOException failure){throw ExceptionHandler.fail("RESOURCE_CORRUPT","Unable to materialize package resource");}
    if(clone)ImportService.recordCloneTiming(c,"resource-preparation",resourceStarted);
    graphStarted=System.nanoTime();
    for(Object raw:sourceObjects) {
        var source=ValueCodec.map(raw);
        String sourceId=(String)source.get("id");
        Node clazz=classNodes.get(source.get("classId"));
        if(clazz==null){
            String classId=classes.get(source.get("classId"));
            if(classId==null)c.fail("VALIDATION_FAILED","Object Class is outside the package");
            clazz=repo.entity("Class",namespace,classId);
        }
        Object selected=objectMappings.get(sourceId);
        Node object=selected instanceof String targetId?repo.entity("Object",namespace,targetId):null;
        if(selected instanceof String&&object==null)c.fail("PLAN_STALE","A selected matching Object is no longer available");
        if(object==null) {
            object=repo.create("Object",namespace,c.actorId,Json.map("position",source.getOrDefault("position",List.of(0.0,0.0))));
            repo.assignNew(object,clazz,c.actorId);
            createdObjects++;
        }else if(!Objects.equals(repo.objectClass(object),clazz))c.fail("PLAN_STALE","A selected matching Object changed Class");
        if(objectNodes!=null)objectNodes.put(sourceId,object);
        String targetId=CoreRepository.id(object);
        objects.store(sourceId,targetId);
        mapping.store(sourceId,targetId);
    }
    for(Object raw:(List<?>)graph.get("memberships")) {
        var membership=ValueCodec.map(raw);
        Node object=objectBySource.apply(membership.get("objectId"));
        if(object==null)c.fail("VALIDATION_FAILED","Membership Object is outside the package");
        memberships.store((String)membership.get("id"),CoreRepository.id(repo.membership(object)));
    }
    if(clone)repo.beginCloneGeometryBatch(namespace);
    for(Object raw:(List<?>)graph.get("descriptors")) {
        var source=ValueCodec.map(raw);
        Node object=objectBySource.apply(source.get("objectId"));
        if(object==null)c.fail("VALIDATION_FAILED","Descriptor owner is outside the package");
        String name=(String)source.get("name");
        Node clazz=repo.objectClass(object);
        var key=new DeclarationKey(CoreRepository.id(clazz),name);
        String type=declaredTypes.get(key);
        if(type==null){
            Node declaration=repo.declaration(clazz,name);
            if(declaration==null)c.fail("VALIDATION_FAILED","Descriptor declaration is missing");
            type=(String)declaration.getProperty("type");
            if(declaredTypes.size()<CACHED_SCHEMA_LIMIT)declaredTypes.put(key,type);
        }
        Object incoming=ExchangePackageCodec.decodeValue(type,source.get("value")),value=incoming;
        Node descriptor=allObjectsNew?null:repo.descriptor(object,name);
        if(descriptor==null) {
            if("DResource".equals(type)&&value!=null) {
                String mappedResource=resourcesMap.get((String)ValueCodec.map(value).get("resourceId"));
                if(mappedResource==null)c.fail("RESOURCE_CORRUPT","Package resource reference is missing");
                value=Json.map("resourceId",mappedResource);
            }
            descriptor=repo.attach("Descriptor",object,c.actorId,Json.map("name",name));
            repo.writeImportedValue(descriptor,type,value,c.actorId,imported);
        }else {
            Object existing=repo.descriptorValue(descriptor);
            boolean equal="DResource".equals(type)&&incoming!=null
                ? resourceEquivalent(resourceRecords.get((String)ValueCodec.map(incoming).get("resourceId")),existing,namespace)
                : Objects.equals(existing,incoming);
            if(!equal)c.fail("PLAN_STALE","Matched Descriptor changed after analysis");
        }
        descriptors.store((String)source.get("id"),CoreRepository.id(descriptor));
        if("DGeometry".equals(type)&&source.get("geometryId") instanceof String sourceGeometry) {
            Node geometry=repo.descriptorGeometry(descriptor);
            if(geometry!=null) {
                String targetId=CoreRepository.id(geometry);
                geometriesMap.store(sourceGeometry,targetId);
                mapping.store(sourceGeometry,targetId);
            }
        }
    }
    for(Object raw:(List<?>)graph.get("relationships")) {
        var edge=ValueCodec.map(raw);
        Node source=objectBySource.apply(edge.get("sourceId")),target=objectBySource.apply(edge.get("targetId"));
        if(source==null||target==null)c.fail("VALIDATION_FAILED","Relationship endpoint is outside the package");
        String label=(String)edge.get("label");
        var relation=allObjectsNew?null:repo.relationship(source,target,label);
        if(relation==null)relation=repo.createRelationship(source,target,label,
            edge.containsKey("weight")?Json.map("weight",edge.get("weight")):Map.of(),c.actorId);
        relationships.store((String)edge.get("id"),CoreRepository.id(relation));
    }
    for(Object raw:(List<?>)graph.get("classRelationships")){var edge=ValueCodec.map(raw);Node source=repo.entity("Class",namespace,classes.get(edge.get("sourceId"))),target=repo.entity("Class",namespace,classes.get(edge.get("targetId")));if(source==null||target==null)c.fail("VALIDATION_FAILED","Class Relationship endpoint is outside the package");var relation=repo.relationship(source,target,(String)edge.get("label"));if(relation==null)relation=repo.createRelationship(source,target,(String)edge.get("label"),Map.of(),c.actorId);classRelationships.store((String)edge.get("id"),CoreRepository.id(relation));}
    Map<String,String> mappedNames=new AbstractMap<>(){@Override public String get(Object key){Object value=classMap.get(key);return value instanceof String text?text:null;}@Override public Set<Entry<String,String>> entrySet(){return Collections.emptySet();}};for(Object raw:(List<?>)graph.get("patterns")){var p=ValueCodec.map(raw);Map<String,Object> definition=ImportSemantics.mapPatternClasses(ValueCodec.map(p.get("definition")),mappedNames);Node existing=repo.find("Pattern",Map.of("namespaceId",namespace,"name",p.get("name")));if(existing==null)existing=repo.create("Pattern",namespace,c.actorId,Json.map("name",p.get("name"),"definition",Json.write(definition),"comment",p.getOrDefault("comment","")));else if(!ImportSemantics.samePatternDefinition((String)existing.getProperty("definition"),definition,ImportSemantics.namespaceSchema(repo,namespace))||!Objects.equals(existing.getProperty("comment",""),p.getOrDefault("comment","")))c.fail("IMPORT_CONFLICT","Pattern name conflicts");patterns.store((String)p.get("id"),CoreRepository.id(existing));}
    for(Object raw:(List<?>)graph.get("userTools")){var tool=ValueCodec.map(raw);Node existing=repo.find("UserTool",Map.of("namespaceId",namespace,"name",tool.get("name")));if(existing==null)existing=repo.create("UserTool",namespace,c.actorId,Json.map("name",tool.get("name"),"data",tool.get("data"),"comment",tool.getOrDefault("comment","")));else if(!Objects.equals(existing.getProperty("data"),tool.get("data")))c.fail("IMPORT_CONFLICT","User Tool name conflicts");userTools.store((String)tool.get("id"),CoreRepository.id(existing));}
    if(clone) {
        new PatternService(c).validateNamespace(namespace);
        ImportService.recordCloneTiming(c,"graph-materialization",graphStarted);
        long spatialStarted=System.nanoTime();
        repo.finishCloneGeometryBatch();
        ImportService.recordCloneTiming(c,"spatial-index",spatialStarted);
    }
    long waiting=System.nanoTime();
    if(overlapPublication)try{imported.finishPublication();}
    catch(IOException failure){throw ExceptionHandler.fail("RESOURCE_CORRUPT","Unable to materialize package resource");}
    if(clone&&overlapPublication) {
        ImportService.recordCloneTiming(c,"resource-publication-window",resourceStarted);
        ImportService.recordCloneTiming(c,"resource-publication-wait",waiting);
    }
    var identityMappings=Json.map("Namespace",Map.of((String)pkg.manifest().get("sourceNamespaceId"),namespace),"Class",classes,"ClassDescriptor",classDescriptors,"Object",objects,"DResource",resourcesMap,"DGeometry",geometriesMap,"Descriptor",descriptors,"Membership",memberships,"Relationship",relationships,"ClassRelationship",classRelationships,"Pattern",patterns,"UserTool",userTools);return Json.map("mapping",mapping,"identityMappings",identityMappings,"resourceMapping",resourcesMap,"createdClasses",longCount(classes),"createdObjects",createdObjects,"createdResources",longCount(resourcesMap),"createdRelationships",longSize((Collection<?>)graph.get("relationships")));
    }
}

private static boolean fitsHeapMappings(Map<String,Object> graph) {
    long entries=0;
    for(Object rows:graph.values())entries+=longSize((List<?>)rows);
    for(Object row:(List<?>)graph.get("classes"))entries+=longSize((List<?>)ValueCodec.map(row).get("descriptors"));
    // The global identity map and import-owned resource IDs may duplicate category entries.
    entries=2*entries+longSize((List<?>)graph.get("resources"));
    if(entries>MAX_HEAP_MAPPING_ENTRIES)return false;
    var runtime=Runtime.getRuntime();
    long available=runtime.maxMemory()-(runtime.totalMemory()-runtime.freeMemory());
    return entries*256<=available/4;
}

private void publishStagedResources(Map<String,Object> graph,Set<String> selected,Path content,
        ResourceRepository.ImportedResources imported,ImportScratch.Index<String> resourcesMap,
        ImportScratch.Index<String> mapping,boolean overlapPublication)throws IOException {
    final long byteLimit=64L*1024*1024;
    int fileLimit=selected.size()>=128?128:1;
    var pendingIds=new ArrayList<String>(fileLimit);
    var pending=new ArrayList<ResourceRepository.ImportedResources.Source>(fileLimit);
    long bytes=0;
    for(Object raw:(List<?>)graph.get("resources")){
        var source=ValueCodec.map(raw);
        String id=(String)source.get("id");
        if(!selected.contains(id))continue;
        long length=((Number)source.get("bytes")).longValue();
        if(!pending.isEmpty()&&(pending.size()==fileLimit||length>byteLimit-bytes)){
            recordPublishedResources(imported,pending,pendingIds,resourcesMap,mapping,overlapPublication);
            bytes=0;
        }
        String checksum=ResourceFiles.hash(source.get("sha256"));
        Path payload=resources.files.path(resources.files.root.relativize(content.resolve(checksum)).toString());
        pendingIds.add(id);
        pending.add(new ResourceRepository.ImportedResources.Source(payload,(String)source.get("filename"),
            (String)source.getOrDefault("mediaType","application/octet-stream"),length,checksum));
        bytes+=length;
    }
    if(!pending.isEmpty())recordPublishedResources(imported,pending,pendingIds,resourcesMap,mapping,overlapPublication);
}

private void recordPublishedResources(ResourceRepository.ImportedResources imported,
        List<ResourceRepository.ImportedResources.Source> sources,List<String> sourceIds,
        ImportScratch.Index<String> resourcesMap,ImportScratch.Index<String> mapping,boolean overlapPublication)throws IOException {
    var destinationIds=overlapPublication?imported.scheduleBatch(sources,c.timestamp):imported.createBatch(sources,c.timestamp);
    for(int i=0;i<sourceIds.size();i++){
        resourcesMap.store(sourceIds.get(i),destinationIds.get(i));
        mapping.store(sourceIds.get(i),destinationIds.get(i));
    }
    sources.clear();
    sourceIds.clear();
}

private void extractResource(ZipFile zip,String checksum,Path staged,long expected)throws IOException {
    var entry=zip.getEntry("resources/"+checksum);
    if(entry==null)throw new IOException("Package resource content is missing");
    Files.createDirectories(staged.getParent());
    try(var input=zip.getInputStream(entry);var output=Files.newOutputStream(staged,StandardOpenOption.CREATE_NEW)) {
        byte[] bytes=new byte[64*1024];
        long remaining=expected;
        for(int count;(count=input.read(bytes))!=-1;){
            c.state.kernel.assertOpen();
            if(count>remaining)throw new IOException("Package resource length changed");
            output.write(bytes,0,count);
            remaining-=count;
        }
        if(remaining!=0)throw new IOException("Package resource length changed");
    }
}

private static long longCount(Map<?,?> values){long count=0;for(Object ignored:values.keySet())count=Math.addExact(count,1);return count;}
private static long longSize(Collection<?> values){return values instanceof LongSized sized?sized.longSize():values.size();}

private Set<String> allResourceIds(Map<String,Object> graph,ImportScratch scratch){
    Map<String,Boolean> selected=scratch.map();for(Object raw:(List<?>)graph.get("resources")){var resource=ValueCodec.map(raw);selected.put((String)resource.get("id"),true);}return stringSet(selected);
}

private Map<String,String> resourceRecordIndex(Map<String,Object> graph,ImportScratch scratch){Map<String,String> records=scratch.map();for(Object raw:(List<?>)graph.get("resources")){var resource=ValueCodec.map(raw);records.put((String)resource.get("id"),Json.write(resource));}return records;}

/** Select only package resources that a current Descriptor write will attach. */
private Set<String> resourcesForDescriptorWrites(Map<String,Object> graph,String namespace,Map<String,Object> objectMappings,ImportScratch scratch,Map<String,String> records){
    Map<String,String> declarations=scratch.map(),objectClasses=scratch.map();Map<String,Boolean> selected=scratch.map();
    for(Object raw:(List<?>)graph.get("classes")){var clazz=ValueCodec.map(raw);String classId=(String)clazz.get("id");for(Object fieldRaw:(List<?>)clazz.get("descriptors")){var field=ValueCodec.map(fieldRaw);declarations.put(Json.write(List.of(classId,field.get("name"))),(String)field.get("type"));}}
    for(Object raw:(List<?>)graph.get("objects")){var object=ValueCodec.map(raw);objectClasses.put((String)object.get("id"),(String)object.get("classId"));}
    for(Object raw:(List<?>)graph.get("descriptors")){
        var source=ValueCodec.map(raw);String sourceObject=(String)source.get("objectId"),classId=objectClasses.get(sourceObject);
        String type=classId==null?null:declarations.get(Json.write(List.of(classId,source.get("name"))));
        if(!"DResource".equals(type)||source.get("value")==null)continue;
        Object decoded=ExchangePackageCodec.decodeValue(type,source.get("value"));Object rawResourceId=ValueCodec.map(decoded).get("resourceId");if(!(rawResourceId instanceof String resourceId))continue;
        Object selectedObject=objectMappings.get(sourceObject);if(!(selectedObject instanceof String targetObjectId)){selected.put(resourceId,true);continue;}
        Node targetObject=repo.entity("Object",namespace,targetObjectId);if(targetObject==null)c.fail("PLAN_STALE","A selected matching Object is no longer available");
        Node existing=repo.descriptor(targetObject,(String)source.get("name"));if(existing==null){selected.put(resourceId,true);continue;}
        Object current=repo.descriptorValue(existing);if(!resourceEquivalent(records.get(resourceId),current,namespace))c.fail("PLAN_STALE","Matched Descriptor changed after analysis");
    }
    return stringSet(selected);
}

private boolean resourceEquivalent(String sourceJson,Object targetValue,String namespace){
    if(sourceJson==null||targetValue==null)return false;Object targetId=ValueCodec.map(targetValue).get("resourceId");if(!(targetId instanceof String id))return false;
    Map<String,Object> source=Json.read(sourceJson);Node destination=resources.resource(namespace,id);return destination!=null
        &&Objects.equals(source.get("sha256"),destination.getProperty("checksum",null))
        &&Objects.equals(source.get("bytes"),destination.getProperty("bytes",null))
        &&Objects.equals(source.get("mediaType"),destination.getProperty("mediaType",null))
        &&Objects.equals(source.get("filename"),destination.getProperty("filename",null));
}

private static Set<String> stringSet(Map<String,Boolean> values){return new AbstractSet<>(){
    @Override public boolean contains(Object value){return values.containsKey(value);}
    @Override public int size(){return values.size();}
    @Override public Iterator<String> iterator(){var rows=values.entrySet().iterator();return new Iterator<>(){public boolean hasNext(){return rows.hasNext();}public String next(){return rows.next().getKey();}};}
};}

/** Existing-Namespace imports publish only resources reachable from current typed Descriptor values. */
static Set<String> currentDescriptorResourceIds(Map<String,Object> graph){
    var declarations=new HashMap<String,Map<String,String>>();
    for(Object raw:(List<?>)graph.get("classes")){var clazz=ValueCodec.map(raw);var fields=new HashMap<String,String>();for(Object fieldRaw:(List<?>)clazz.get("descriptors")){var field=ValueCodec.map(fieldRaw);fields.put((String)field.get("name"),(String)field.get("type"));}declarations.put((String)clazz.get("id"),fields);}
    var objectClasses=new HashMap<String,String>();for(Object raw:(List<?>)graph.get("objects")){var object=ValueCodec.map(raw);objectClasses.put((String)object.get("id"),(String)object.get("classId"));}
    var resources=new HashSet<String>();
    for(Object raw:(List<?>)graph.get("descriptors")){var descriptor=ValueCodec.map(raw);String classId=objectClasses.get(descriptor.get("objectId"));String type=declarations.getOrDefault(classId,Map.of()).get(descriptor.get("name"));if(!"DResource".equals(type)||descriptor.get("value")==null)continue;Object value=ExchangePackageCodec.decodeValue(type,descriptor.get("value"));if(value instanceof Map<?,?> reference&&reference.get("resourceId") instanceof String id)resources.add(id);}
    return resources;
}

/** Disk-backed production variant for large imports. */
static Set<String> currentDescriptorResourceIds(Map<String,Object> graph,ImportScratch scratch){
    Map<String,String> declarations=scratch.map(),objectClasses=scratch.map();Map<String,Boolean> resources=scratch.map();
    for(Object raw:(List<?>)graph.get("classes")){var clazz=ValueCodec.map(raw);String classId=(String)clazz.get("id");for(Object fieldRaw:(List<?>)clazz.get("descriptors")){var field=ValueCodec.map(fieldRaw);declarations.put(Json.write(List.of(classId,field.get("name"))),(String)field.get("type"));}}
    for(Object raw:(List<?>)graph.get("objects")){var object=ValueCodec.map(raw);objectClasses.put((String)object.get("id"),(String)object.get("classId"));}
    for(Object raw:(List<?>)graph.get("descriptors")){var descriptor=ValueCodec.map(raw);String classId=objectClasses.get(descriptor.get("objectId"));String type=classId==null?null:declarations.get(Json.write(List.of(classId,descriptor.get("name"))));if(!"DResource".equals(type)||descriptor.get("value")==null)continue;Object value=ExchangePackageCodec.decodeValue(type,descriptor.get("value"));if(value instanceof Map<?,?> reference&&reference.get("resourceId") instanceof String id)resources.put(id,true);}
    return new AbstractSet<>(){@Override public boolean contains(Object value){return resources.containsKey(value);}@Override public int size(){return resources.size();}@Override public Iterator<String> iterator(){var rows=resources.entrySet().iterator();return new Iterator<>(){public boolean hasNext(){return rows.hasNext();}public String next(){return rows.next().getKey();}};}};
}

}
