package deposit.common;

import java.util.*;
import org.neo4j.graphdb.Node;

/** Passive contracts shared by query planning, execution and graph access. */
public final class QueryContracts {
    private QueryContracts() {}

    public record ClassInfo(String id, Map<String,String> types) {}
    public record Field(String binding, String name, String type, String variable) {}
    public record Cell(String type, Object value, boolean present, boolean applicable) {
        public Cell(String type,Object value,boolean present){this(type,value,present,true);}
    }
    public record Selection(List<String> classIds, Set<String> objectIds) {}
    public record Step(String classId,Set<String> parents) {}
    /** Per root Class, ordered shortest-path steps for each declared destination. */
    public record Routes(Map<String,Map<String,List<Step>>> byRoot,Integer maxHops) {}

    /** Native path expansion from either bound endpoint. */
    public record Link(String left,String right,String fromLeft,String fromRight) {}
    public record Branch(List<Link> links,Map<String,Object> terms) {}

    public record Expressions(String cypher,Map<String,Object> parameters,Set<Field> fields) {}

    /** Immutable repository input. Binding iteration order determines returned Object columns. */
    public record ExecutionPlan(String cypher, Map<String,Object> parameters,
                                Map<String,Selection> bindings, List<Field> fields, Routes routes, Expressions expressions,
                                java.util.function.Supplier<java.util.stream.Stream<Branch>> branches) {
        public ExecutionPlan(String cypher,Map<String,Object> parameters,Map<String,Selection> bindings,List<Field> fields) {
            this(cypher,parameters,bindings,fields,null,null,null);
        }
        public ExecutionPlan {
            parameters = Collections.unmodifiableMap(new LinkedHashMap<>(parameters));
            bindings = Collections.unmodifiableMap(new LinkedHashMap<>(bindings));
            fields = List.copyOf(fields);
        }
    }

    /** One graph row whose fields are decoded on demand by query execution. */
    public record Binding(Map<String,Node> objects, Map<String,String> classes, java.util.function.Function<Field,Cell> field,
                          Map<String,Object> raw, List<String> ids, Map<Node,Object> decodedDescriptors) {
        public Binding(Map<String,Node> objects,java.util.function.Function<Field,Cell> field,Map<String,Object> raw,List<String> ids) {
            this(objects,Map.of(),field,raw,ids,Map.of());
        }
        public Binding(Map<String,Node> objects,Map<Field,Cell> fields,Map<String,Object> raw,List<String> ids) {
            this(objects,fields::get,raw,ids);
        }
        public Cell cell(Field key) {return field.apply(key);}
    }
}
