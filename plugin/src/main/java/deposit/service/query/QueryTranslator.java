package deposit.service.query;

import deposit.common.*;
import deposit.common.QueryContracts.*;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import static deposit.service.query.QueryParser.*;

/** Typed logical plan and parameterized relational core; no database access. */
public final class QueryTranslator {
    public record Projection(Select item,Field field,String binding,String classId,String name,String type) {}
    public static final class QueryPlan {
        public final ParsedQuery parsed;public String cypher;
        public final Map<String,Object> parameters=new LinkedHashMap<>();
        public final LinkedHashMap<String,Selection> bindings=new LinkedHashMap<>();
        public final List<Field> fields=new ArrayList<>();public final List<Projection> projections=new ArrayList<>();
        public final Map<Predicate,Field> predicates=new IdentityHashMap<>();public final Map<Predicate,Object> values=new IdentityHashMap<>();
        public final Map<Relation,String> relations=new IdentityHashMap<>();public final List<Integer> order=new ArrayList<>();
        private Routes routes;
        private int rootRangePosition;
        public boolean aggregate,collect;
        private List<Map<String,Object>> columns;
        public List<Map<String,Object>> columns(){return columns;}
        public ExecutionPlan executionPlan(){return executionPlan(null);}
        public boolean canResumeByBinding() {
            return routes!=null&&!aggregate&&!collect&&!parsed.distinct()&&order.isEmpty();
        }
        public List<String> deferredGeometryColumns() {
            if(aggregate||collect||parsed.distinct()||predicates.values().stream().anyMatch(f->f.type().equals("DGeometry")))
                return List.of();
            return projections.stream().filter(p->p.type().equals("DGeometry")).map(Projection::name).toList();
        }
        public ExecutionPlan executionPlan(String resumeRoot) {
            if(resumeRoot==null)return new ExecutionPlan(cypher,parameters,bindings,fields,routes);
            var bound=new LinkedHashMap<>(parameters);
            bound.put("resumeRoot",resumeRoot);
            String resumed=cypher.substring(0,rootRangePosition)+" WITH o0 WHERE o0.id >= $resumeRoot"+cypher.substring(rootRangePosition);
            return new ExecutionPlan(resumed,bound,bindings,fields,routes);
        }
        QueryPlan(ParsedQuery p){parsed=p;}
    }
    private final QueryPlan plan;
    private final Function<String,ClassInfo> schema;
    private final Function<Set<String>,Map<String,ClassInfo>> schemas;
    private final Supplier<Map<String,Set<String>>> classGraph;
    private final Runnable check;
    private final Map<Selector,Selector> aliases=new LinkedHashMap<>();
    private final Map<String,Ref> scalars=new HashMap<>();
    private final Map<Selector,String> variables=new LinkedHashMap<>();
    private final Map<Selector,Map<String,ClassInfo>> classes=new HashMap<>();
    private final Map<Selector,Set<String>> ids=new HashMap<>();
    private final Map<String,Object> input;
    private final Map<String,String> parameterTypes=new HashMap<>();
    private final Set<String> used=new HashSet<>();
    private int count;

    private QueryTranslator(ParsedQuery parsed,Function<String,ClassInfo> schema,Function<Set<String>,Map<String,ClassInfo>> schemas,
            Supplier<Map<String,Set<String>>> classGraph,Map<String,Object> input,Runnable check) {
        plan=new QueryPlan(parsed);
        this.schema=schema;
        this.schemas=schemas;
        this.classGraph=classGraph;
        this.input=input;
        this.check=check;
    }
    public static QueryPlan translateToCypher(ParsedQuery parsed,String namespace,Integer maxHops,Function<String,ClassInfo> schema,
            Function<Set<String>,Map<String,ClassInfo>> schemas,Supplier<Map<String,Set<String>>> classGraph,
            Map<String,Object> parameters,Runnable check) {
        return new QueryTranslator(parsed,schema,schemas,classGraph,parameters,check).translate(namespace,maxHops);
    }
    private String param(Object value){String key="q"+count++;plan.parameters.put(key,value);return "$"+key;}
    private Map<String,ClassInfo> resolve(Selector source) {
        check.run();
        return classes.computeIfAbsent(source,key->{
            if(key.name()!=null)return Map.of(key.name(),schema.apply(key.name()));
            if(key.ids()!=null) {
                Object value=key.ids();
                if(value instanceof Parameter p) {
                    used.add(p.name());
                    if(!input.containsKey(p.name()))throw invalid("Missing query parameter: "+p.name());
                    value=input.get(p.name());
                }
                var selected=new LinkedHashSet<String>();
                for(Object id:value instanceof List<?> list?list:Collections.singletonList(value)) {
                    check.run();
                    selected.add(RequestContext.uuid(id));
                }
                ids.put(key,selected);
            }
            return schemas.apply(ids.get(key));
        });
    }
    private Selector reference(Selector ref) {
        if(aliases.containsKey(ref))return ref;
        var matches=aliases.entrySet().stream().filter(e->e.getValue().equals(ref)).map(Map.Entry::getKey).toList();
        if(matches.size()>1)throw invalid("Ambiguous Object reference");
        return matches.isEmpty()?ref:matches.getFirst();
    }
    private Selection selection(Selector source,Collection<ClassInfo> alternatives) {
        return new Selection(alternatives.stream().map(ClassInfo::id).toList(),ids.get(source));
    }
    private String binding(Selector ref) {
        return variables.computeIfAbsent(ref,key->{
            Selector source=aliases.getOrDefault(key,key);
            String variable="o"+variables.size();
            var alternatives=resolve(source);
            // A standalone *.field ranges only over Classes declaring the selected field(s).
            if(source.name()==null) {
                var refs=plan.parsed.select().stream().filter(s->key.equals(selected(s))).map(Select::ref).toList();
                if(!refs.isEmpty()&&refs.stream().noneMatch(Ref::objectOnly)) {
                    var eligible=new LinkedHashMap<String,ClassInfo>();
                    alternatives.forEach((name,info)->{
                        if(refs.stream().anyMatch(r->r.allFields()?!info.types().isEmpty():info.types().containsKey(r.field())))
                            eligible.put(name,info);
                    });
                    alternatives=eligible;
                }
            }
            plan.bindings.put(variable,selection(source,alternatives.values()));
            return variable;
        });
    }
    private Selector selected(Select item) {
        if(item.function()==null&&item.ref().objectOnly()&&item.alias()!=null)return new Selector(item.alias());
        return reference(item.ref().selector());
    }
    private Field field(String binding,String name,String type) {
        for(Field f:plan.fields)if(f.binding().equals(binding)&&f.name().equals(name)&&f.type().equals(type))return f;
        Field field=new Field(binding,name,type,"d"+plan.fields.size());
        plan.fields.add(field);
        return field;
    }
    private Field field(Ref original) {
        Ref ref=original.objectOnly()?scalars.getOrDefault(original.selector().name(),original):original;
        if(ref.field()==null)throw invalid("Expected Descriptor reference");
        Selector key=reference(ref.selector());
        String variable=binding(key);
        var types=resolve(aliases.getOrDefault(key,key)).values().stream().map(c->c.types().get(ref.field()))
            .filter(Objects::nonNull).distinct().toList();
        if(types.isEmpty())throw missing(ref.field());
        if(types.size()>1)throw typeError("Ambiguous Descriptor type");
        return field(variable,ref.field(),types.getFirst());
    }
    private static RuntimeException missing(String name) {
        return ExceptionHandler.fail("NOT_FOUND","Descriptor declaration not found: "+name);
    }
    private void expand(Select item,Set<String> names) {
        Ref ref=item.ref();
        Selector key=selected(item),source=aliases.getOrDefault(key,key);
        String variable=binding(key);
        var alternatives=resolve(source);
        boolean multi=source.name()==null;
        if(ref.objectOnly()&&(source.ids()!=null||source.name()!=null||item.function()!=null)) {
            String name=ref.selector().name();
            project(item,null,variable,null,name==null?"OBJ":name,names);
            return;
        }
        int before=plan.projections.size();
        for(var entry:alternatives.entrySet()) {
            check.run();
            ClassInfo info=entry.getValue();
            String prefix=multi?entry.getKey():ref.selector().name();
            String classId=multi?info.id():null;
            if(ref.objectOnly())project(item,null,variable,classId,prefix,names);
            else for(var descriptor:info.types().entrySet()) {
                String name=descriptor.getKey();
                if(ref.allFields()||name.equals(ref.field()))
                    project(item,field(variable,name,descriptor.getValue()),variable,classId,prefix+"."+name,names);
            }
        }
        if(plan.projections.size()==before&&ref.field()!=null&&(source.name()!=null||!alternatives.isEmpty()))
            throw missing(ref.field());
    }
    private void project(Select s,Field f,String b,String classId,String defaultName,Set<String> names) {
        boolean allClasses=s.ref().objectOnly()&&s.ref().selector().name()==null&&s.ref().selector().ids()==null;
        String name=s.alias()==null||allClasses&&s.function()==null?defaultName:s.alias();
        if(!names.add(name))throw invalid("Duplicate output name: "+name);
        String type=f==null?"Object":f.type();
        String fn=s.function();if(fn!=null){if(fn.equals("COLLECT")){if(f==null||plan.parsed.select().size()!=1||plan.parsed.distinct())throw invalid("COLLECT must be a standalone Descriptor projection");plan.collect=true;}
                else {plan.aggregate=true;if(fn.equals("COUNT"))type="Integer";else {if(f==null)throw typeError("Aggregate requires a Descriptor");if(Set.of("SUM","AVG","STDEV","PERCENTILE").contains(fn)){if(!Set.of("Integer","Float").contains(type))throw typeError("Numeric aggregate requires numeric values");if(!fn.equals("SUM"))type="Float";}else if(!comparable(type))throw typeError("MIN/MAX requires a comparable type");}}}
        plan.projections.add(new Projection(s,f,b,classId,name,type));
    }
    private QueryPlan translate(String namespace,Integer maxHops) {
        plan.parameters.put("namespaceId",namespace);
        for(Select s:plan.parsed.select())if(s.function()==null&&s.ref().objectOnly()&&s.alias()!=null) {
            if(aliases.putIfAbsent(new Selector(s.alias()),s.ref().selector())!=null)throw invalid("Duplicate Object alias");
        }
        for(Select s:plan.parsed.select())if(s.function()==null&&!s.ref().objectOnly()&&s.alias()!=null) {
            if(aliases.containsKey(new Selector(s.alias()))||scalars.putIfAbsent(s.alias(),s.ref())!=null)throw invalid("Alias collision");
        }
        Select anchor=plan.parsed.select().stream().filter(s->s.function()==null).findFirst().orElse(plan.parsed.select().getFirst());
        binding(selected(anchor));
        var names=new HashSet<String>();
        for(Select s:plan.parsed.select())expand(s,names);
        plan.columns=plan.projections.stream().map(p->Json.map("name",p.name,"type",p.type)).toList();
        resolvePredicates(plan.parsed.where());
        for(Order order:plan.parsed.order()) {
            int found=-1;
            Ref ref=order.ref();
            String name=ref.selector().name()+(ref.field()==null?"":"."+ref.field());
            for(int i=0;i<plan.projections.size();i++) {
                Projection p=plan.projections.get(i);
                if(ref.selector().name()!=null&&name.equals(p.name)||ref.equals(p.item.ref())&&p.item.function()==null) {
                    if(found!=-1)throw invalid("Ambiguous ORDER BY");
                    found=i;
                }
            }
            if(found<0)throw invalid("ORDER BY must reference a selected item");
            if(!comparable(plan.projections.get(found).type))throw typeError("Column is not orderable");
            plan.order.add(found);
        }
        var relations=new ArrayList<Relation>();
        gather(plan.parsed.where(),relations);
        if(!relations.isEmpty())validateConnectivity(plan.parsed.where(),plan.bindings.keySet());
        else if(plan.bindings.size()>1)plan.routes=routes(maxHops);

        var sql=new StringBuilder("CYPHER 25");
        var objectVariables=plan.routes==null?List.copyOf(plan.bindings.keySet()):List.of("o0");
        for(String variable:objectVariables)appendMembership(sql,variable,plan.bindings.get(variable));
        var filters=new LinkedHashMap<Field,Object>();
        collectRequiredEqualities(plan.parsed.where(),filters);
        filters.forEach((field,value)->{
            if(objectVariables.contains(field.binding()))appendDescriptor(sql,field.binding(),field,value);
        });
        plan.rootRangePosition=sql.length();
        var returns=new ArrayList<>(objectVariables);
        for(Relation r:relations) {
            String key="r"+plan.relations.size();
            plan.relations.put(r,key);
            returns.add(relation(r)+" AS "+key);
        }
        if(!used.equals(input.keySet()))throw invalid("Unreferenced query parameter");
        sql.append(" RETURN ").append(String.join(",",returns)).append(" ORDER BY ")
            .append(String.join(",",objectVariables.stream().map(v->v+".id").toList()));
        plan.cypher=sql.toString();
        return plan;
    }
    private void appendMembership(StringBuilder sql,String variable,Selection selection) {
        String clazz="c"+count++;
        sql.append(" MATCH (scope:Namespace {id:$namespaceId})-[:CONTAINS]->(").append(variable)
            .append(":Object:DepositLive {namespaceId:$namespaceId})-[:MEMBER_OF {namespaceId:$namespaceId}]->(")
            .append(clazz).append(":Class:DepositLive {namespaceId:$namespaceId})<-[:CONTAINS]-(scope)")
            .append(" WHERE ").append(clazz).append(".id IN ").append(param(selection.classIds()));
        if(selection.objectIds()!=null)sql.append(" AND ").append(variable).append(".id IN ").append(param(List.copyOf(selection.objectIds())));
    }
    private void collectRequiredEqualities(Expr expr,Map<Field,Object> filters) {
        if(expr instanceof Logic logic&&logic.op().equals("AND")) {
            collectRequiredEqualities(logic.left(),filters);
            collectRequiredEqualities(logic.right(),filters);
        } else if(expr instanceof Predicate predicate&&predicate.op().equals("=")) {
            Field field=plan.predicates.get(predicate);
            if(field.type().equals("String")&&plan.values.get(predicate) instanceof String value)filters.putIfAbsent(field,value);
        }
    }
    private void appendDescriptor(StringBuilder sql,String owner,Field field,Object value) {
        sql.append(" MATCH (").append(owner).append(")-[:HAS_DESCRIPTOR]->(")
            .append(field.variable()).append(":Descriptor:DepositLive {namespaceId:$namespaceId,ownerId:")
            .append(owner).append(".id,name:").append(param(field.name())).append(",value:").append(param(value)).append("})");
    }
    private Routes routes(Integer maxHops) {
        var graph=classGraph.get();
        var targets=new HashSet<String>();
        plan.bindings.forEach((key,selection)->{if(!key.equals("o0"))targets.addAll(selection.classIds());});
        var byRoot=new HashMap<String,Map<String,List<Step>>>();
        for(String root:plan.bindings.get("o0").classIds()) {
            // Breadth-first order puts every shortest parent before its children, even in a cycle.
            var distance=new LinkedHashMap<String,Integer>();
            var parents=new HashMap<String,Set<String>>();
            var queue=new ArrayDeque<String>();
            distance.put(root,0);
            queue.add(root);
            while(!queue.isEmpty()) {
                check.run();
                String node=queue.remove();
                int depth=distance.get(node)+1;
                for(String next:graph.getOrDefault(node,Set.of())) {
                    check.run();
                    if(distance.putIfAbsent(next,depth)==null)queue.add(next);
                    if(distance.get(next)==depth)parents.computeIfAbsent(next,k->new HashSet<>()).add(node);
                }
            }
            var paths=new HashMap<String,List<Step>>();
            byRoot.put(root,paths);
            for(String target:targets) {
                check.run();
                Integer depth=distance.get(target);
                if(depth==null||depth==0)continue; // use scoped Object reachability
                if(maxHops!=null&&depth>maxHops) {
                    paths.put(target,List.of());
                    continue;
                }
                var needed=new HashSet<String>();
                var steps=new ArrayDeque<Step>();
                needed.add(target);
                for(String id:distance.reversed().keySet())if(!root.equals(id)&&needed.contains(id)) {
                    check.run();
                    steps.addFirst(new Step(id,parents.get(id)));
                    needed.addAll(parents.get(id));
                }
                paths.put(target,List.copyOf(steps));
            }
        }
        return new Routes(byRoot,maxHops);
    }
    private void resolvePredicates(Expr expr){check.run();if(expr instanceof Logic l){resolvePredicates(l.left());if(l.right()!=null)resolvePredicates(l.right());}else if(expr instanceof Predicate p){Field f=field(p.ref());plan.predicates.put(p,f);if(!p.op().startsWith("IS")){if(Set.of("<",">","<=",">=").contains(p.op())&&!comparable(f.type()))throw typeError("Descriptor supports equality only");Object value=normalize(p.value(),f.type(),p.op().equals("IN"));plan.values.put(p,value);}}}
    private Object normalize(Object value,String type,boolean list){if(value instanceof Parameter p){used.add(p.name());if(!input.containsKey(p.name()))throw invalid("Missing query parameter: "+p.name());String usage=type+(list?"[]":"");if(parameterTypes.putIfAbsent(p.name(),usage)!=null&&!parameterTypes.get(p.name()).equals(usage))throw typeError("Parameter used with incompatible types");value=input.get(p.name());}
        if(list){if(value==null)return null;if(!(value instanceof List<?> values))throw typeError("IN requires a list");var result=new ArrayList<Object>();for(Object item:values)result.add(normalize(item,type,false));return result;}return ValueCodec.normalize(type,value);}
    private String outer(Selector ref){return variables.get(reference(ref));}
    private String endpoint(Selector ref,Map<Selector,String> locals) {
        String variable=outer(ref);
        return variable!=null?variable:locals.computeIfAbsent(ref,k->"e"+count++);
    }
    private String relation(Relation r) {
        var locals=new LinkedHashMap<Selector,String>();
        String a=endpoint(r.left(),locals),b=endpoint(r.right(),locals);
        String path="p"+count++,left=r.direction()<0?"<-":"-",right=r.direction()>0?"->":"-";
        var s=new StringBuilder("EXISTS {");
        locals.forEach((ref,variable)->appendMembership(s,variable,selection(ref,resolve(ref).values())));
        s.append(" MATCH ").append(path).append("=(").append(a).append(")").append(left)
            .append("[:RELATED_TO*").append(r.min()).append("..").append(r.max()).append("]")
            .append(right).append("(").append(b).append(")")
            .append(" WHERE all(x IN nodes(").append(path).append(") WHERE x:Object AND x:DepositLive AND x.namespaceId=$namespaceId")
            .append(" AND EXISTS { MATCH (scope)-[:CONTAINS]->(x)-[:MEMBER_OF {namespaceId:$namespaceId}]->")
            .append("(:Class:DepositLive {namespaceId:$namespaceId})<-[:CONTAINS]-(scope) })")
            .append(" AND all(e IN relationships(").append(path).append(") WHERE e.namespaceId=$namespaceId");
        if(r.label()!=null)s.append(" AND e.label=").append(param(r.label()));
        return s.append(") }").toString();
    }
    private static void gather(Expr e,List<Relation> result){if(e instanceof Relation r)result.add(r);if(e instanceof Logic l){gather(l.left(),result);gather(l.right(),result);}}
    private List<Set<String>> alternatives(Expr e){return alternatives(e,false);}
    private List<Set<String>> alternatives(Expr e,boolean negated){check.run();if(e instanceof Relation r){String a=outer(r.left()),b=outer(r.right());return List.of(a==null||b==null?Set.of():Set.of(a+"\u0000"+b));}if(e instanceof Logic l){if(l.op().equals("NOT"))return alternatives(l.left(),!negated);var a=alternatives(l.left(),negated);var b=alternatives(l.right(),negated);var result=new ArrayList<Set<String>>();if(l.op().equals(negated?"AND":"OR")){result.addAll(a);result.addAll(b);if(result.size()>4096)throw ExceptionHandler.fail("LIMIT_EXCEEDED","Query Boolean planning complexity exceeded");}else for(var x:a)for(var y:b){check.run();var set=new HashSet<>(x);set.addAll(y);result.add(set);if(result.size()>4096)throw ExceptionHandler.fail("LIMIT_EXCEEDED","Query Boolean planning complexity exceeded");}return result;}return List.of(Set.of());}
    private void validateConnectivity(Expr e,Set<String> bindings){for(var edges:alternatives(e)){var reached=new HashSet<String>();reached.add(bindings.iterator().next());boolean changed;do{changed=false;for(String edge:edges){String[] pair=edge.split("\u0000",-1);if(reached.contains(pair[0])||reached.contains(pair[1])){changed|=reached.add(pair[0]);changed|=reached.add(pair[1]);}}}while(changed);if(!reached.containsAll(bindings))throw invalid("Disconnected outer bindings in Boolean alternative");}}
    public static boolean comparable(String type){return !Set.of("List","DDict","Point","DGeometry","DResource").contains(type);}
    public static RuntimeException typeError(String message){return ExceptionHandler.fail("TYPE_CONFLICT",message);}
}
