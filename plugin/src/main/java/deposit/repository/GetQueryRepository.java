package deposit.repository;

import deposit.common.*;
import deposit.common.QueryContracts.*;
import java.util.*;
import java.util.stream.*;
import org.neo4j.graphdb.*;

/** Owns graph reads and repository-result lifetime, always in the injected transaction. */
public final class GetQueryRepository {
    private static final Label LIVE=Label.label("DepositLive");
    private static final Label OBJECT=Label.label("Object"),CLASS=Label.label("Class"),NAMESPACE=Label.label("Namespace");
    private static final RelationshipType HAS_DESCRIPTOR=RelationshipType.withName("HAS_DESCRIPTOR");
    private static final RelationshipType MEMBER_OF=RelationshipType.withName("MEMBER_OF");
    private static final RelationshipType RELATED_TO=RelationshipType.withName("RELATED_TO"),CONTAINS=RelationshipType.withName("CONTAINS");
    private static final int CACHED_NEIGHBORS=32_768;
    private final Transaction tx;private final CoreRepository core;private final String namespace;
    public GetQueryRepository(RequestContext c){tx=c.tx;core=new CoreRepository(tx,c.timestamp);namespace=c.namespaceId;}
    public ClassInfo schema(String name){Node clazz=core.find("Class",Map.of("namespaceId",namespace,"name",name));if(clazz==null||!clazz.hasLabel(Label.label("DepositLive")))throw ExceptionHandler.fail("NOT_FOUND","Class not found: "+name);
        var types=new LinkedHashMap<String,String>();for(Node d:core.children(clazz,"ClassDescriptor"))if(d.hasLabel(Label.label("DepositLive"))&&core.owner(d).equals(clazz))types.put((String)d.getProperty("name"),(String)d.getProperty("type"));return new ClassInfo(CoreRepository.id(clazz),types);}
    public Map<String,Set<String>> classGraph(Runnable check) {
        var graph=new HashMap<String,Set<String>>();
        for(var edge:core.relationships(namespace,"ClassRelationship",check)) {
            Node start=edge.getStartNode(),end=edge.getEndNode();
            if(!namespace.equals(edge.getProperty("namespaceId",null))
                    ||!start.hasLabel(LIVE)||!end.hasLabel(LIVE))continue;
            String source=CoreRepository.id(start),target=CoreRepository.id(end);
            graph.computeIfAbsent(source,key->new HashSet<>()).add(target);
            graph.computeIfAbsent(target,key->new HashSet<>()).add(source);
        }
        return graph;
    }
    public Stream<Binding> execute(ExecutionPlan plan,Runnable check,boolean deferGeometry) {
        check.run();
        var traversal=new ImplicitTraversal(check);
        if(plan.rootScan()!=null) {
            return scanRoots(plan.rootScan(),check)
                .flatMap(root->expandImplicit(plan,root,Map.of(),traversal,check,deferGeometry));
        }
        Result result=tx.execute(plan.cypher(),plan.parameters());
        var iterator=new Spliterators.AbstractSpliterator<Map<String,Object>>(Long.MAX_VALUE,Spliterator.ORDERED) {
            @Override public boolean tryAdvance(java.util.function.Consumer<? super Map<String,Object>> action) {
                check.run();
                if(!result.hasNext()){result.close();return false;}
                action.accept(result.next());
                return true;
            }
        };
        return StreamSupport.stream(iterator,false).onClose(result::close).flatMap(raw->{
            if(!plan.implicitRoutes().isEmpty())return expandImplicit(plan,(Node)raw.get("o0"),raw,traversal,check,deferGeometry);
            var objects=new LinkedHashMap<String,Node>();
            int n=0;
            for(String name:plan.bindings().keySet())objects.put(name,(Node)raw.get("o"+n++));
            return Stream.of(binding(objects,raw,check,deferGeometry));
        });
    }
    private Stream<Node> scanRoots(RootScan scan,Runnable check) {
        Node clazz=core.entity("Class",namespace,scan.classId());
        if(clazz==null||!liveInScope(clazz,CLASS)||!contained(clazz))return Stream.empty();
        var roots=new TreeMap<String,Node>();
        try(var memberships=clazz.getRelationships(Direction.INCOMING,MEMBER_OF)) {
            for(Relationship membership:memberships) {
                check.run();
                if(!namespace.equals(membership.getProperty("namespaceId",null)))continue;
                Node root=membership.getStartNode();
                if(!liveInScope(root,OBJECT))continue;
                String id=CoreRepository.id(root);
                if((scan.firstId()==null||id.compareTo(scan.firstId())>=0)&&contained(root))roots.put(id,root);
            }
        }
        return roots.values().stream();
    }

    private Stream<Binding> expandImplicit(ExecutionPlan plan,Node root,Map<String,Object> raw,ImplicitTraversal traversal,
            Runnable check,boolean deferGeometry) {
        var rootBinding=new LinkedHashMap<String,Node>();
        rootBinding.put(plan.bindings().keySet().iterator().next(),root);
        Stream<LinkedHashMap<String,Node>> combinations=Stream.of(rootBinding);
        for(ImplicitRoute route:plan.implicitRoutes()) {
            List<Node> candidates=traversal.reachable(root,route);
            combinations=combinations.flatMap(row->candidates.stream().map(candidate->{
                check.run();
                var copy=new LinkedHashMap<>(row);
                copy.put(route.binding(),candidate);
                return copy;
            }));
        }
        return combinations.map(objects->binding(objects,raw,check,deferGeometry));
    }
    private final class ImplicitTraversal {
        private final Runnable check;
        private final Map<Node,Map<String,Set<Node>>> adjacency=new HashMap<>();
        private final Map<Node,Optional<String>> classIds=new HashMap<>();
        private int cachedNeighbors;

        ImplicitTraversal(Runnable check) {this.check=check;}

        private Map<String,Set<Node>> neighbors(Node node) {
            var found=adjacency.get(node);
            if(found!=null)return found;
            var byClass=new HashMap<String,Set<Node>>();
            try(var edges=node.getRelationships(RELATED_TO)) {
                for(Relationship edge:edges) {
                    check.run();
                    if(!namespace.equals(edge.getProperty("namespaceId",null)))continue;
                    Node other=edge.getOtherNode(node);
                    if(!liveInScope(other,OBJECT))continue;
                    Relationship membership=core.membership(other);
                    if(membership==null||!namespace.equals(membership.getProperty("namespaceId",null)))continue;
                    Node clazz=membership.getEndNode();
                    if(classIds.size()>=CACHED_NEIGHBORS)classIds.clear();
                    classIds.computeIfAbsent(clazz,key->liveInScope(key,CLASS)&&contained(key)
                        ?Optional.of(CoreRepository.id(key)):Optional.empty()).ifPresent(id->
                        byClass.computeIfAbsent(id,key->new HashSet<>()).add(other));
                }
            }
            int cost=1+byClass.values().stream().mapToInt(Set::size).sum();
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

        private List<Node> reachable(Node root,ImplicitRoute route) {
            if(route.layers().isEmpty())return Collections.singletonList(null);
            Set<Node> frontier=Set.of(root);
            for(List<String> classes:route.layers()) {
                var next=new HashSet<Node>();
                for(Node node:frontier) {
                    var neighbors=neighbors(node);
                    for(String clazz:classes) {
                        check.run();
                        for(Node candidate:neighbors.getOrDefault(clazz,Set.of())) {
                            check.run();
                            next.add(candidate);
                        }
                    }
                }
                if(next.isEmpty())return Collections.singletonList(null);
                frontier=next;
            }
            List<Node> candidates=frontier.stream().filter(this::isContained).sorted(Comparator.comparing(CoreRepository::id)).toList();
            return candidates.isEmpty()?Collections.singletonList(null):candidates;
        }

        private boolean isContained(Node node) {
            check.run();
            return contained(node);
        }
    }
    private boolean liveInScope(Node node,Label label) {
        return node.hasLabel(label)&&node.hasLabel(LIVE)&&namespace.equals(node.getProperty("namespaceId",null));
    }
    private boolean contained(Node node) {
        Relationship owner=node.getSingleRelationship(CONTAINS,Direction.INCOMING);
        return owner!=null&&owner.getStartNode().hasLabel(NAMESPACE)&&namespace.equals(CoreRepository.id(owner.getStartNode()));
    }
    private Binding binding(Map<String,Node> objects,Map<String,Object> raw,Runnable check,boolean deferGeometry) {
        var ids=objects.values().stream().map(node->node==null?null:CoreRepository.id(node)).toList();
        var fields=new HashMap<Field,Cell>();
        return new Binding(objects,field->fields.computeIfAbsent(field,f->{
            check.run();
            Node descriptor=descriptor(objects.get(f.binding()),f.name());
            Object value=descriptor==null?null:core.descriptorValue(descriptor,f.type());
            if(!deferGeometry||!f.type().equals("DGeometry"))value=ValueCodec.normalize(f.type(),value);
            return new Cell(f.type(),value,descriptor!=null);
        }),raw,ids);
    }
    private Node descriptor(Node object,String name) {
        if(object==null)return null;
        Node descriptor=core.descriptor(object,name);
        if(descriptor==null||!descriptor.hasLabel(LIVE))return null;
        Relationship owner=descriptor.getSingleRelationship(HAS_DESCRIPTOR,Direction.INCOMING);
        return owner!=null&&object.equals(owner.getStartNode())?descriptor:null;
    }
    public Map<String,Object> portable(Node object){return core.data(object);}
}
