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
    private static final RelationshipType RELATED_TO=RelationshipType.withName("RELATED_TO"),CONTAINS=RelationshipType.withName("CONTAINS");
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
    public Stream<Binding> execute(ExecutionPlan plan,Runnable check) {
        check.run();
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
            if(!plan.implicitRoutes().isEmpty())return expandImplicit(plan,raw,check);
            var objects=new LinkedHashMap<String,Node>();
            int n=0;
            for(String name:plan.bindings().keySet())objects.put(name,(Node)raw.get("o"+n++));
            return Stream.of(binding(objects,raw,check));
        });
    }
    private Stream<Binding> expandImplicit(ExecutionPlan plan,Map<String,Object> raw,Runnable check) {
        Node root=(Node)raw.get("o0");
        var rootBinding=new LinkedHashMap<String,Node>();
        rootBinding.put(plan.bindings().keySet().iterator().next(),root);
        Stream<LinkedHashMap<String,Node>> combinations=Stream.of(rootBinding);
        for(ImplicitRoute route:plan.implicitRoutes()) {
            List<Node> candidates=reachable(root,route,check);
            combinations=combinations.flatMap(row->candidates.stream().map(candidate->{
                check.run();
                var copy=new LinkedHashMap<>(row);
                copy.put(route.binding(),candidate);
                return copy;
            }));
        }
        return combinations.map(objects->binding(objects,raw,check));
    }
    private List<Node> reachable(Node root,ImplicitRoute route,Runnable check) {
        if(route.layers().isEmpty())return Collections.singletonList(null);
        Set<Node> frontier=Set.of(root);
        for(List<String> classes:route.layers()) {
            var next=new HashSet<Node>();
            for(Node node:frontier)try(var edges=node.getRelationships(RELATED_TO)) {
                for(Relationship edge:edges) {
                    check.run();
                    Node other=edge.getOtherNode(node);
                    if(!namespace.equals(edge.getProperty("namespaceId",null))||!liveInScope(other,OBJECT))continue;
                    Relationship membership=core.membership(other);
                    if(membership==null||!namespace.equals(membership.getProperty("namespaceId",null)))continue;
                    Node clazz=membership.getEndNode();
                    if(liveInScope(clazz,CLASS)&&classes.contains(CoreRepository.id(clazz))&&contained(clazz))next.add(other);
                }
            }
            if(next.isEmpty())return Collections.singletonList(null);
            frontier=next;
        }
        List<Node> candidates=frontier.stream().filter(this::contained).sorted(Comparator.comparing(CoreRepository::id)).toList();
        return candidates.isEmpty()?Collections.singletonList(null):candidates;
    }
    private boolean liveInScope(Node node,Label label) {
        return node.hasLabel(label)&&node.hasLabel(LIVE)&&namespace.equals(node.getProperty("namespaceId",null));
    }
    private boolean contained(Node node) {
        Relationship owner=node.getSingleRelationship(CONTAINS,Direction.INCOMING);
        return owner!=null&&owner.getStartNode().hasLabel(NAMESPACE)&&namespace.equals(CoreRepository.id(owner.getStartNode()));
    }
    private Binding binding(Map<String,Node> objects,Map<String,Object> raw,Runnable check) {
        var ids=objects.values().stream().map(node->node==null?null:CoreRepository.id(node)).toList();
        var fields=new HashMap<Field,Cell>();
        return new Binding(objects,field->fields.computeIfAbsent(field,f->{
            check.run();
            Node descriptor=descriptor(objects.get(f.binding()),f.name());
            return new Cell(f.type(),descriptor==null?null:ValueCodec.normalize(f.type(),core.descriptorValue(descriptor,f.type())),descriptor!=null);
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
