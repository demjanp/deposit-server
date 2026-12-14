package deposit.repository;

import deposit.common.*;
import deposit.common.QueryContracts.*;
import java.util.*;
import java.util.stream.*;
import org.neo4j.graphdb.*;

/** Owns graph reads and repository-result lifetime, always in the injected transaction. */
public final class GetQueryRepository {
    private static final Label LIVE=Label.label("DepositLive");
    private static final Label DESCRIPTOR=Label.label("Descriptor");
    private static final Label OBJECT=Label.label("Object"),CLASS=Label.label("Class"),NAMESPACE=Label.label("Namespace");
    private static final RelationshipType HAS_DESCRIPTOR=RelationshipType.withName("HAS_DESCRIPTOR");
    private static final RelationshipType MEMBER_OF=RelationshipType.withName("MEMBER_OF");
    private static final RelationshipType RELATED_TO=RelationshipType.withName("RELATED_TO"),CONTAINS=RelationshipType.withName("CONTAINS");
    private static final int CACHED_NEIGHBORS=32_768;
    private static final Comparator<Node> SCHEMA_ORDER=Comparator.<Node>comparingLong(
        n->((Number)n.getProperty("order",0L)).longValue()).thenComparing(CoreRepository::id);
    private final Transaction tx;private final CoreRepository core;private final String namespace;
    private final Map<String,ClassInfo> schemasById=new HashMap<>();
    public GetQueryRepository(RequestContext c){tx=c.tx;core=new CoreRepository(tx,c.timestamp);namespace=c.namespaceId;}
    public ClassInfo schema(String name) {
        Node clazz=core.find("Class",Map.of("namespaceId",namespace,"name",name));
        if(clazz==null||!liveInScope(clazz,CLASS)||!contained(clazz))throw ExceptionHandler.fail("NOT_FOUND","Class not found: "+name);
        return schema(clazz);
    }
    private ClassInfo schema(Node clazz) {
        String id=CoreRepository.id(clazz);
        ClassInfo cached=schemasById.get(id);
        if(cached!=null)return cached;
        var types=new LinkedHashMap<String,String>();
        for(Node d:core.children(clazz,"ClassDescriptor").stream().sorted(SCHEMA_ORDER).toList())
            if(d.hasLabel(LIVE)&&core.owner(d).equals(clazz))types.put((String)d.getProperty("name"),(String)d.getProperty("type"));
        var info=new ClassInfo(id,types);
        schemasById.put(id,info);
        return info;
    }
    public Map<String,ClassInfo> schemas(Set<String> ids,Runnable check) {
        var selected=new TreeSet<>(SCHEMA_ORDER);
        if(ids==null) {
            for(Node clazz:core.nodes("Class",Map.of("namespaceId",namespace))) {
                check.run();
                if(liveInScope(clazz,CLASS)&&contained(clazz))selected.add(clazz);
            }
        } else for(String id:ids) {
            check.run();
            Node object=core.entity("Object",namespace,id);
            if(object==null||!liveInScope(object,OBJECT)||!contained(object))continue;
            Node clazz=memberClass(object);
            if(clazz!=null&&liveInScope(clazz,CLASS)&&contained(clazz))selected.add(clazz);
        }
        var classes=new LinkedHashMap<String,ClassInfo>();
        for(Node clazz:selected) {
            check.run();
            classes.put((String)clazz.getProperty("name"),schema(clazz));
        }
        return classes;
    }
    private Node memberClass(Node object) {
        Relationship membership=core.membership(object);
        return membership!=null&&namespace.equals(membership.getProperty("namespaceId",null))?membership.getEndNode():null;
    }
    public Map<String,Set<String>> classGraph(Runnable check) {
        var graph=new HashMap<String,Set<String>>();
        for(var edge:core.relationships(namespace,"ClassRelationship",check)) {
            Node start=edge.getStartNode(),end=edge.getEndNode();
            if(!namespace.equals(edge.getProperty("namespaceId",null))
                    ||!liveInScope(start,CLASS)||!liveInScope(end,CLASS)||!contained(start)||!contained(end))continue;
            String source=CoreRepository.id(start),target=CoreRepository.id(end);
            graph.computeIfAbsent(source,key->new HashSet<>()).add(target);
            graph.computeIfAbsent(target,key->new HashSet<>()).add(source);
        }
        return graph;
    }
    public Stream<Binding> execute(ExecutionPlan plan,Runnable check,boolean deferGeometry,Set<String> objectBindings) {
        check.run();
        var traversal=new ImplicitTraversal(check);
        Result result=tx.execute(plan.cypher(),plan.parameters());
        var iterator=new Spliterators.AbstractSpliterator<Map<String,Object>>(Long.MAX_VALUE,Spliterator.ORDERED) {
            private boolean empty=true;
            @Override public boolean tryAdvance(java.util.function.Consumer<? super Map<String,Object>> action) {
                check.run();
                if(!result.hasNext()){
                    result.close();
                    if(empty&&plan.routes()!=null&&plan.expressions()!=null)evaluate(plan.expressions(),List.of(),check);
                    return false;
                }
                empty=false;
                try {
                    action.accept(result.next());
                    return true;
                }catch(RuntimeException failure){
                    result.close();
                    throw failure;
                }
            }
        };
        var roots=StreamSupport.stream(iterator,false).onClose(result::close);
        if(plan.routes()==null)return filter(plan,roots.map(raw->binding(Map.of("o0",(Node)raw.get("o0")),
            Map.of(),check,deferGeometry,objectBindings)),check);
        return roots.flatMap(raw->traversal.expand(plan,(Node)raw.get("o0"),deferGeometry,objectBindings));
    }
    private Stream<Binding> filter(ExecutionPlan plan,Stream<Binding> bindings,Runnable check) {
        if(plan.expressions()==null)return bindings;
        var source=bindings.iterator();
        var batches=new Spliterators.AbstractSpliterator<Binding>(Long.MAX_VALUE,Spliterator.ORDERED) {
            private Iterator<Binding> matches=Collections.emptyIterator();
            private boolean started;
            @Override public boolean tryAdvance(java.util.function.Consumer<? super Binding> action) {
                try {
                    while(!matches.hasNext()){
                        check.run();
                        if(started&&!source.hasNext())return false;
                        // Compile even on an empty graph. A bad expression must not look like zero matches.
                        started=true;
                        var batch=new ArrayList<Binding>();
                        while(batch.size()<200&&source.hasNext())batch.add(source.next());
                        matches=evaluate(plan.expressions(),batch,check).iterator();
                    }
                    action.accept(matches.next());
                    return true;
                }catch(RuntimeException failure){
                    bindings.close();
                    throw failure;
                }
            }
        };
        return StreamSupport.stream(batches,false).onClose(bindings::close);
    }
    private List<Binding> evaluate(Expressions expressions,List<Binding> batch,Runnable check){
        var rows=new ArrayList<Map<String,Object>>();
        for(Binding binding:batch){
            check.run();
            var row=new HashMap<String,Object>();
            row.put("i",(long)rows.size());
            binding.objects().forEach((key,node)->row.put(key,node==null?null:CoreRepository.id(node)));
            row.putAll(binding.raw());
            for(Field field:expressions.fields()){
                Cell cell=binding.cell(field);
                row.put(field.variable(),ValueCodec.nativeValue(field.type(),cell.value()));
                row.put(field.variable()+"Present",cell.present());
            }
            rows.add(row);
        }
        var parameters=new HashMap<>(expressions.parameters());
        parameters.put("rows",rows);
        var matches=new Binding[batch.size()];
        try(var result=tx.execute(expressions.cypher(),parameters)){
            while(result.hasNext()){
                check.run();
                var values=result.next();
                int index=((Number)values.get("i")).intValue();
                Binding b=batch.get(index);
                matches[index]=new Binding(b.objects(),b.classes(),b.field(),values,b.ids(),b.decodedDescriptors());
            }
        }catch(QueryExecutionException failure){
            throw expressionError(failure);
        }
        return Arrays.stream(matches).filter(Objects::nonNull).toList();
    }
    public Map<String,Map<String,Object>> aggregate(String cypher,List<Map<String,Object>> rows,Runnable check){
        var groups=new HashMap<String,Map<String,Object>>();
        try(var result=tx.execute(cypher,Map.of("rows",rows))){
            while(result.hasNext()){
                check.run();
                var values=result.next();
                groups.put((String)values.getOrDefault("g",""),values);
            }
        }catch(QueryExecutionException failure){
            throw expressionError(failure);
        }
        return groups;
    }
    private RuntimeException expressionError(QueryExecutionException failure){
        String status=failure.getStatusCode();
        if(status.endsWith("ArithmeticError"))return ExceptionHandler.fail("LIMIT_EXCEEDED","Expression arithmetic error");
        if(status.endsWith("TypeError")||failure.getMessage().contains("Type mismatch"))
            return ExceptionHandler.fail("TYPE_CONFLICT","Incompatible expression types");
        return ExceptionHandler.fail("VALIDATION_FAILED","Invalid Cypher expression");
    }
    private final class ImplicitTraversal {
        private final Runnable check;
        private final Map<Node,Map<String,List<Node>>> adjacency=new HashMap<>();
        private final Map<Node,Optional<String>> classIds=new HashMap<>();
        private int cachedNeighbors;

        private Map<String,List<Step>> paths;
        private final Set<String> intermediates=new HashSet<>();
        private Map<String,Set<Node>> reachable;

        ImplicitTraversal(Runnable check) {this.check=check;}

        Stream<Binding> expand(ExecutionPlan plan,Node root,boolean deferGeometry,Set<String> objectBindings) {
            String rootClass=CoreRepository.id(core.objectClass(root));
            paths=plan.routes().byRoot().get(rootClass);
            reachable=null;
            intermediates.clear();
            for(var path:paths.values())for(Step step:path)intermediates.addAll(step.parents());
            var unique=new HashMap<List<String>,Binding>();
            var branches=plan.branches()==null?Stream.of(new Branch(List.of(),Map.of())):plan.branches().get();
            branches.forEach(branch->{
                check.run();
                var seed=Map.of("o0",root,rootClass,root);
                var rows=new HashSet<Map<String,Node>>();
                complete(plan,Set.of(seed),branch.links(),rows);
                var candidates=rows.stream().map(row->binding(row,branch.terms(),check,deferGeometry,objectBindings));
                // Only a qualifying extension in this same alternative can subsume a null fragment.
                try(var matches=filter(plan,candidates,check)) {
                    var qualified=matches.toList();
                    for(Binding b:qualified) {
                        check.run();
                        if(b.objects().containsValue(null)&&qualified.stream().anyMatch(other->{
                            check.run();
                            return b!=other&&b.objects().entrySet().stream().allMatch(e->
                                e.getValue()==null||e.getValue().equals(other.objects().get(e.getKey())));
                        }))continue;
                        unique.putIfAbsent(b.ids(),b);
                    }
                }
            });
            return unique.values().stream().sorted((a,b)->{
                check.run();
                for(int i=0;i<a.ids().size();i++) {
                    int cmp=Comparator.<String>nullsLast(Comparator.naturalOrder()).compare(a.ids().get(i),b.ids().get(i));
                    if(cmp!=0)return cmp;
                }
                return 0;
            });
        }

        private void complete(ExecutionPlan plan,Set<Map<String,Node>> rows,List<Link> links,Set<Map<String,Node>> out) {
            var pending=new ArrayList<>(links);
            while(!pending.isEmpty()&&!rows.isEmpty()) {
                check.run();
                var bound=rows.iterator().next().keySet();
                Link link=pending.stream().filter(l->bound.contains(l.left())||bound.contains(l.right())).findFirst().orElse(null);
                if(link==null) {
                    // Another component can join through any of its automatically reachable endpoints.
                    var endpoints=new LinkedHashSet<String>();
                    for(Link l:pending){endpoints.add(l.left());endpoints.add(l.right());}
                    for(String variable:endpoints) {
                        var attached=automatic(plan,rows,variable);
                        attached.removeIf(row->row.get(variable)==null);
                        if(!attached.isEmpty())complete(plan,attached,pending,out);
                    }
                    return;
                }
                pending.remove(link);
                boolean forward=bound.contains(link.left());
                String start=forward?link.left():link.right(),end=forward?link.right():link.left();
                // The native branch filter also checks every additional constraint on an assigned pair.
                if(bound.contains(end))continue;
                var next=new HashSet<Map<String,Node>>();
                var params=new HashMap<>(plan.expressions().parameters());
                for(var row:rows) {
                    check.run();
                    params.put("start",row.get(start));
                    try(var result=tx.execute(forward?link.fromLeft():link.fromRight(),params)) {
                        while(result.hasNext()) {
                            check.run();
                            var match=result.next();
                            Node node=(Node)match.get(end);
                            var copy=new HashMap<>(row);
                            copy.put(end,node);
                            witness(copy,node);
                            for(Object via:(List<?>)match.get("via"))witness(copy,(Node)via);
                            next.add(copy);
                        }
                    }
                }
                rows=next;
            }
            if(rows.isEmpty())return;
            for(String variable:plan.bindings().keySet())
                if(!rows.iterator().next().containsKey(variable))rows=automatic(plan,rows,variable);
            for(var row:rows) {
                check.run();
                // Only logical slots, never hidden Class witnesses, contribute to tuple identity.
                var selected=new LinkedHashMap<String,Node>();
                for(String key:plan.bindings().keySet())selected.put(key,row.get(key));
                out.add(selected);
            }
        }

        private void witness(Map<String,Node> row,Node node) {
            String clazz=CoreRepository.id(core.objectClass(node));
            if(intermediates.contains(clazz))row.putIfAbsent(clazz,node);
        }

        private Set<Map<String,Node>> automatic(ExecutionPlan plan,Set<Map<String,Node>> rows,String variable) {
            Selection selection=plan.bindings().get(variable);
            var next=new HashSet<Map<String,Node>>();
            for(String target:selection.classIds()) {
                check.run();
                List<Step> path=paths.get(target);
                if(path==null) {
                    if(reachable==null)reachable=reachable(rows.iterator().next().get("o0"),plan.routes().maxHops());
                    for(var row:rows)extend(next,row,variable,reachable.getOrDefault(target,Set.of()),selection.objectIds());
                    continue;
                }
                if(path.isEmpty()) {
                    for(var row:rows)put(next,row,variable,null);
                    continue;
                }
                Set<Map<String,Node>> partial=rows;
                for(Step step:path) {
                    boolean shared=intermediates.contains(step.classId());
                    var extended=new HashSet<Map<String,Node>>();
                    for(var row:partial) {
                        check.run();
                        // An additional alias gets its own leaf even when this Class connects siblings.
                        Node witness=row.get(step.classId());
                        boolean alias=target.equals(step.classId())&&witness!=null&&
                            plan.bindings().keySet().stream().anyMatch(k->witness.equals(row.get(k)));
                        if(!alias&&row.containsKey(step.classId())) {
                            extended.add(row);
                            continue;
                        }
                        var candidates=new HashSet<Node>();
                        for(String parent:step.parents()) {
                            Node node=row.get(parent);
                            if(node!=null)candidates.addAll(neighbors(node).getOrDefault(step.classId(),List.of()));
                        }
                        if(shared&&!alias)extend(extended,row,step.classId(),candidates,null);
                        else extend(extended,row,variable,candidates,selection.objectIds());
                    }
                    partial=extended;
                }
                for(var row:partial) {
                    if(row.containsKey(variable)) {
                        next.add(row);
                        continue;
                    }
                    Node object=row.get(target);
                    if(object!=null&&selection.objectIds()!=null&&!selection.objectIds().contains(CoreRepository.id(object)))object=null;
                    put(next,row,variable,object);
                }
            }
            if(selection.classIds().isEmpty())for(var row:rows)put(next,row,variable,null);
            return next;
        }
        private void extend(Set<Map<String,Node>> out,Map<String,Node> row,String key,Set<Node> candidates,Set<String> ids) {
            boolean matched=false;
            for(Node candidate:candidates) {
                check.run();
                if(ids!=null&&!ids.contains(CoreRepository.id(candidate)))continue;
                put(out,row,key,candidate);
                matched=true;
            }
            if(!matched)put(out,row,key,null);
        }
        private void put(Set<Map<String,Node>> out,Map<String,Node> row,String key,Node object) {
            check.run();
            var copy=new HashMap<>(row);
            copy.put(key,object);
            out.add(copy);
        }

        private Map<String,List<Node>> neighbors(Node node) {
            var found=adjacency.get(node);
            if(found!=null)return found;
            var byClass=new HashMap<String,List<Node>>();
            try(var edges=node.getRelationships(RELATED_TO)) {
                for(Relationship edge:edges) {
                    check.run();
                    if(!namespace.equals(edge.getProperty("namespaceId",null)))continue;
                    Node other=edge.getOtherNode(node);
                    if(!liveInScope(other,OBJECT)||!contained(other))continue;
                    Node clazz=memberClass(other);
                    if(clazz==null)continue;
                    if(classIds.size()>=CACHED_NEIGHBORS)classIds.clear();
                    classIds.computeIfAbsent(clazz,key->liveInScope(key,CLASS)&&contained(key)
                        ?Optional.of(CoreRepository.id(key)):Optional.empty()).ifPresent(id->
                        byClass.computeIfAbsent(id,key->new ArrayList<>()).add(other));
                }
            }
            int cost=1+byClass.values().stream().mapToInt(List::size).sum();
            if(cost<=CACHED_NEIGHBORS) {
                if(cachedNeighbors+cost>CACHED_NEIGHBORS) {
                    adjacency.clear();
                    cachedNeighbors=0;
                }
                adjacency.put(node,byClass);
                cachedNeighbors+=cost;
            }
            return byClass;
        }

        private Map<String,Set<Node>> reachable(Node root,Integer maxHops) {
            var found=new HashMap<String,Set<Node>>();
            // The old positive-length connectivity predicate can reach the root itself
            // only by a real cycle, never by traversing one edge out and straight back.
            record Visit(Node first,int depth) {}
            var visited=new HashMap<Node,Visit>();
            visited.put(root,new Visit(null,0));
            var queue=new ArrayDeque<Node>();
            queue.add(root);
            while(!queue.isEmpty()) {
                Node node=queue.remove();
                Visit from=visited.get(node);
                int depth=from.depth()+1;
                if(maxHops!=null&&depth>maxHops)break;
                for(var group:neighbors(node).entrySet())for(Node other:group.getValue()) {
                    check.run();
                    Visit old=visited.putIfAbsent(other,new Visit(node.equals(root)?other:from.first(),depth));
                    if(old==null) {
                        queue.add(other);
                        found.computeIfAbsent(group.getKey(),k->new HashSet<>()).add(other);
                    } else if((node.equals(root)||!other.equals(root)&&!from.first().equals(old.first()))
                            &&(maxHops==null||depth+old.depth()<=maxHops)) {
                        found.computeIfAbsent(CoreRepository.id(core.objectClass(root)),k->new HashSet<>()).add(root);
                    }
                }
            }
            return found;
        }
    }
    private boolean liveInScope(Node node,Label label) {
        return node.hasLabel(label)&&node.hasLabel(LIVE)&&namespace.equals(node.getProperty("namespaceId",null));
    }
    private boolean contained(Node node) {
        Relationship owner=node.getSingleRelationship(CONTAINS,Direction.INCOMING);
        return owner!=null&&owner.getStartNode().hasLabel(NAMESPACE)&&namespace.equals(CoreRepository.id(owner.getStartNode()));
    }
    private Binding binding(Map<String,Node> objects,Map<String,Object> raw,Runnable check,boolean deferGeometry,
                            Set<String> objectBindings) {
        var ids=objects.values().stream().map(node->node==null?null:CoreRepository.id(node)).toList();
        var fields=new HashMap<Field,Cell>();
        Map<Node,Object> decoded=objectBindings.isEmpty()?Map.of():new HashMap<>();
        var classes=new HashMap<String,String>();
        objects.forEach((key,node)->{if(node!=null)classes.put(key,CoreRepository.id(core.objectClass(node)));});
        return new Binding(objects,classes,field->fields.computeIfAbsent(field,f->{
            check.run();
            Node descriptor=descriptor(objects.get(f.binding()),f.name());
            if(descriptor!=null&&f.type().equals("DGeometry")){
                Node geometry=core.descriptorGeometry(descriptor);
                if(geometry!=null&&!liveInScope(geometry,Label.label("DGeometry")))descriptor=null;
            }
            Object value=descriptor==null?null:core.descriptorValue(descriptor,f.type());
            // Portable objects retain the stored representation, even when a cell needs normalization.
            if(descriptor!=null&&objectBindings.contains(f.binding()))decoded.put(descriptor,value);
            if(value!=null&&f.type().equals("DResource")&&
                    new ResourceRepository(tx,core).resource(namespace,(String)ValueCodec.map(value).get("resourceId"))==null)
                return new Cell(f.type(),null,false);
            if(!deferGeometry||!f.type().equals("DGeometry"))value=ValueCodec.normalize(f.type(),value);
            return new Cell(f.type(),value,descriptor!=null);
        }),raw,ids,decoded);
    }
    private Node descriptor(Node object,String name) {
        if(object==null)return null;
        Node descriptor=core.descriptor(object,name);
        if(descriptor==null||!descriptor.hasLabel(LIVE))return null;
        Relationship owner=descriptor.getSingleRelationship(HAS_DESCRIPTOR,Direction.INCOMING);
        return owner!=null&&object.equals(owner.getStartNode())?descriptor:null;
    }
    public Map<String,Object> portable(Node object,Map<Node,Object> decoded,Runnable check) {
        var data=core.data(object,false);
        var schema=schemasById.get(data.get("classId"));
        var owned=new ArrayList<Node>();
        try(var edges=object.getRelationships(Direction.OUTGOING,HAS_DESCRIPTOR)) {
            for(var edge:edges) {
                check.run();
                Node descriptor=edge.getEndNode();
                if(liveInScope(descriptor,DESCRIPTOR)&&data.get("id").equals(descriptor.getProperty("ownerId",null)))
                    owned.add(descriptor);
            }
        }
        // Match CoreRepository.children ordering, including explicitly null descriptors.
        owned.sort(Comparator.comparing(CoreRepository::id));
        var descriptors=new LinkedHashMap<String,Object>();
        for(Node descriptor:owned) {
            check.run();
            String name=(String)descriptor.getProperty("name");
            String type=schema.types().get(name);
            Object value=decoded.get(descriptor);
            if(value==null&&!decoded.containsKey(descriptor))
                value=type==null?core.descriptorValue(descriptor):core.descriptorValue(descriptor,type);
            descriptors.put(name,value);
        }
        data.put("descriptors",descriptors);
        return data;
    }
}
