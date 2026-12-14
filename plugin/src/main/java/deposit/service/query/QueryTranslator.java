package deposit.service.query;

import deposit.common.*;
import deposit.common.QueryContracts.*;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;
import static deposit.service.query.QueryParser.*;

/** Typed logical plan and parameterized relational core; no database access. */
public final class QueryTranslator {
    public record Projection(Select item,Field field,String binding,String classId,String name,String type) {}
    record GroupKey(String binding,Field field) {}
    public static final class QueryPlan {
        public final ParsedQuery parsed;public String cypher;
        public final Map<String,Object> parameters=new LinkedHashMap<>();
        public final LinkedHashMap<String,Selection> bindings=new LinkedHashMap<>();
        public final List<Field> fields=new ArrayList<>();public final List<Projection> projections=new ArrayList<>();
        public Expressions expressions;
        private Supplier<Stream<Branch>> branches;
        public final List<Integer> order=new ArrayList<>();
        private Routes routes;
        final List<GroupKey> groups=new ArrayList<>();
        String aggregation;
        public boolean aggregate,collect;
        private List<Map<String,Object>> columns;
        public List<Map<String,Object>> columns(){
            if(columns==null)columns=projections.stream().map(p->Json.map("name",p.name,"type",p.type)).toList();
            return columns;
        }
        boolean global(){return aggregate&&groups.isEmpty()&&projections.stream().allMatch(p->p.item.function()!=null);}
        public boolean grouped(){return aggregate||!groups.isEmpty();}
        public ExecutionPlan executionPlan(){return new ExecutionPlan(cypher,parameters,bindings,fields,routes,expressions,branches);}
        public List<String> deferredGeometryColumns() {
            if(grouped()||collect||parsed.distinct()||expressions!=null&&expressions.fields().stream().anyMatch(f->f.type().equals("DGeometry")))
                return List.of();
            return projections.stream().filter(p->p.type().equals("DGeometry")).map(Projection::name).toList();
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
    private final Set<Field> inputs=new LinkedHashSet<>();
    private final Map<String,Object> parameters=new LinkedHashMap<>();
    private final Map<Relation,String> relations=new LinkedHashMap<>();
    private final Map<Expr,String> predicates=new IdentityHashMap<>();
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
                if(value instanceof Parameter p)value=parameter(p);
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
                var refs=plan.parsed.select().stream().filter(s->s.ref()!=null&&key.equals(selected(s))).map(Select::ref).toList();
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
    private Field field(Ref ref) {
        if(ref.field()==null)throw invalid("Expected Descriptor reference");
        Selector key=reference(ref.selector());
        String variable=binding(key);
        var types=resolve(aliases.getOrDefault(key,key)).values().stream().map(c->c.types().get(ref.field()))
            .filter(Objects::nonNull).distinct().toList();
        if(types.isEmpty())throw missing(ref.field());
        if(types.size()>1)throw typeError("Ambiguous Descriptor type");
        Field field=field(variable,ref.field(),types.getFirst());
        inputs.add(field);
        return field;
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
        if(ref.objectOnly()&&(source.ids()!=null||source.name()!=null)) {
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
        String name=s.alias()==null||allClasses?defaultName:s.alias();
        if(!names.add(name))throw invalid("Duplicate output name: "+name);
        String type=f==null?"Object":f.type();
        plan.projections.add(new Projection(s,f,b,classId,name,type));
    }
    private void aggregate(Select s,Set<String> names,List<String> returns,List<String> aggregates) {
        if(!names.add(s.alias()))throw invalid("Duplicate output name: "+s.alias());
        String fn=s.function(),column="a"+plan.projections.size();
        Field field=s.ref()==null?null:descriptor(s.ref());
        boolean object=s.ref()!=null&&s.ref().objectOnly()&&field==null;
        String type=field!=null?field.type():expressionType(s.argument());
        if(fn.equals("COLLECT")){
            if(object||plan.parsed.select().size()!=1||plan.parsed.distinct()||!plan.parsed.group().isEmpty())
                throw invalid("COLLECT must be a standalone value stream");
            plan.collect=true;
        }else{
            plan.aggregate=true;
            if(fn.equals("COUNT"))type="Integer";
            else if(object)throw typeError("Expected a value aggregate argument");
            else if(fn.equals("MIN")||fn.equals("MAX")){
                if(type!=null&&!comparable(type))throw typeError("MIN/MAX requires a comparable type");
            }else{
                if(type!=null&&!Set.of("Integer","Float").contains(type))throw typeError("Numeric aggregate requires numeric values");
                if(!fn.equals("SUM"))type="Float";
            }
            String name=switch(fn){case "PERCENTILE"->"percentileCont";case "STDEV"->"stDev";default->fn.toLowerCase(Locale.ROOT);};
            aggregates.add(name+"("+(s.distinct()?"DISTINCT ":"")+"row."+column+
                (s.percentile()==null?"":", "+s.percentile())+") AS "+column);
        }
        // Direct COLLECT returns the original portable cell, including typed collections.
        if(!plan.collect||field==null)returns.add(render(s.argument())+" AS "+column);
        plan.projections.add(new Projection(s,field,field==null?null:field.binding(),null,s.alias(),type));
    }
    private String expressionType(Expr expr) {
        if(expr instanceof Literal l)return QueryValues.nativeType(l.value());
        if(expr instanceof Parameter p)return QueryValues.nativeType(parameter(p));
        if(expr instanceof Logic||expr instanceof Relation||expr instanceof Missing||expr instanceof Related)return "Boolean";
        if(!(expr instanceof Parts parts)||!(parts.items().getFirst() instanceof Syntax head))return null;
        var items=parts.items();
        if(!items.getLast().equals(new Syntax(")")))return null;
        if(head.text().equals("("))return items.size()==3?expressionType(items.get(1)):null;
        return switch(head.text()){
            case "tofloat(","tofloatornull(","sqrt(","round(","ceil(","ceiling(","floor(","log(","ln(","log10(",
                 "exp(","pi(","e(","rand(","point.distance(","distance(","acos(","asin(","atan(","atan2(","cos(",
                 "cosh(","cot(","coth(","degrees(","haversin(","radians(","sin(","sinh(","tan(","tanh(",
                 "vector.similarity.cosine(","vector.similarity.euclidean(","vector_distance(","vector_norm(" -> "Float";
            case "tointeger(","tointegerornull(","size(","length(","char_length(","character_length(","charlength(",
                 "characterlength(","timestamp(","sign(","string.indexof(","coll.indexof(","vector_dimension_count(" -> "Integer";
            case "tostring(","tostringornull(","tolower(","toupper(","lower(","upper(","trim(","ltrim(","rtrim(",
                 "btrim(","replace(","substring(","left(","right(","valuetype(","randomuuid(","format(",
                 "normalize(","string.join(","string.regexreplace(" -> "String";
            case "toboolean(","tobooleanornull(","isempty(","isnan(","any(","all(","none(","single(",
                 "allreduce(","point.withinbbox(" -> "Boolean";
            case "date(","date.transaction(","date.statement(","date.realtime(","date.truncate(" -> "Date";
            case "datetime(","datetime.transaction(","datetime.statement(","datetime.realtime(","datetime.truncate(",
                 "datetime.fromepoch(","datetime.fromepochmillis(" -> "DateTime";
            case "localdatetime(","localdatetime.transaction(","localdatetime.statement(","localdatetime.realtime(","localdatetime.truncate(" -> "LocalDateTime";
            case "time(","time.transaction(","time.statement(","time.realtime(","time.truncate(" -> "Time";
            case "localtime(","localtime.transaction(","localtime.statement(","localtime.realtime(","localtime.truncate(" -> "LocalTime";
            case "duration(","duration.between(","duration.indays(","duration.inmonths(","duration.inseconds(" -> "Duration";
            case "point(" -> "Point";
            case "tobooleanlist(","tofloatlist(","tointegerlist(","tostringlist(","keys(","split(","range(","tail(",
                 "coll.distinct(","coll.flatten(","coll.insert(","coll.remove(","coll.sort(" -> "List";
            case "properties(" -> "DDict";
            default -> null;
        };
    }
    private QueryPlan translate(String namespace,Integer maxHops) {
        plan.parameters.put("namespaceId",namespace);
        for(Select s:plan.parsed.select())if(s.function()==null&&s.ref().objectOnly()&&s.alias()!=null) {
            if(aliases.putIfAbsent(new Selector(s.alias()),s.ref().selector())!=null)throw invalid("Duplicate Object alias");
        }
        for(Select s:plan.parsed.select())if(s.function()==null&&!s.ref().objectOnly()&&s.alias()!=null) {
            if(aliases.containsKey(new Selector(s.alias()))||scalars.putIfAbsent(s.alias(),s.ref())!=null)throw invalid("Alias collision");
        }
        Select anchor=plan.parsed.select().stream().filter(s->s.function()==null).findFirst().orElse(null);
        if(anchor!=null)binding(selected(anchor));
        var names=new HashSet<String>();
        var returns=new ArrayList<String>();
        returns.add("row.i AS i");
        var aggregates=new ArrayList<String>();
        for(Select s:plan.parsed.select()){
            if(s.function()==null)expand(s,names);
            else aggregate(s,names,returns,aggregates);
        }
        for(Ref ref:plan.parsed.group()){
            if(ref.allFields())throw invalid("Expected an Object or Descriptor group key");
            Field field=descriptor(ref);
            if(field==null&&!ref.objectOnly())throw invalid("Expected a Descriptor group key");
            plan.groups.add(new GroupKey(field==null?binding(reference(ref.selector())):field.binding(),field));
        }
        if(plan.aggregate){
            plan.aggregation="CYPHER 25 UNWIND $rows AS row RETURN "+(plan.global()?"":"row.g AS g, ")+
                String.join(", ",aggregates);
        }
        Expr where=plan.parsed.where();
        if(where!=null||returns.size()>1){
            String filter=where==null?"":" WHERE "+predicate(where);
            if(where!=null&&plan.bindings.size()>1) {
                var links=new IdentityHashMap<Expr,Link>();
                if(collectLinks(where,links)) {
                    var guards=new ArrayList<String>();
                    var choices=choices(where,links,guards);
                    plan.branches=()->choices.apply(false);
                    filter=" WHERE "+String.join(" AND ",guards);
                }
            }
            // Resolve arrow locals only after every ordinary reference has registered its binding.
            var with=new StringBuilder(" WITH row");
            relations.forEach((r,name)->with.append(", ").append(relation(r)).append(" AS ").append(name));
            parameters.put("namespaceId",namespace);
            plan.expressions=new Expressions("CYPHER 25 UNWIND $rows AS row"+with+filter+" RETURN "+String.join(",",returns),
                parameters,inputs);
        }
        if(plan.bindings.isEmpty())throw invalid("Expected an Object binding");
        for(Order order:plan.parsed.order()) {
            int found=-1;
            Ref ref=order.ref();
            String name=ref.selector().name()+(ref.field()==null?"":"."+ref.field());
            for(int i=0;i<plan.projections.size();i++) {
                Projection p=plan.projections.get(i);
                if(ref.selector().name()!=null&&name.equals(p.name)||p.item.function()==null&&ref.equals(p.item.ref())) {
                    if(found!=-1)throw invalid("Ambiguous ORDER BY");
                    found=i;
                }
            }
            if(found<0)throw invalid("ORDER BY must reference a selected item");
            if(plan.projections.get(found).type!=null&&!comparable(plan.projections.get(found).type))throw typeError("Column is not orderable");
            plan.order.add(found);
        }
        if(plan.bindings.size()>1)plan.routes=routes(maxHops);
        var sql=new StringBuilder("CYPHER 25");
        appendMembership(sql,"o0",plan.bindings.get("o0"),this::param);
        var filters=new LinkedHashMap<Field,Object>();
        collectRequiredEqualities(where,filters);
        filters.forEach((field,value)->{
            if(field.binding().equals("o0"))appendDescriptor(sql,"o0",field,value);
        });
        if(!used.equals(input.keySet()))throw invalid("Unreferenced query parameter");
        sql.append(" RETURN o0 ORDER BY o0.id");
        plan.cypher=sql.toString();
        return plan;
    }
    private void appendMembership(StringBuilder sql,String variable,Selection selection,Function<Object,String> bind) {
        String clazz="c"+count++;
        sql.append(" MATCH (scope:Namespace {id:$namespaceId})-[:CONTAINS]->(").append(variable)
            .append(":Object:DepositLive {namespaceId:$namespaceId})-[:MEMBER_OF {namespaceId:$namespaceId}]->(")
            .append(clazz).append(":Class:DepositLive {namespaceId:$namespaceId})<-[:CONTAINS]-(scope)")
            .append(" WHERE ").append(clazz).append(".id IN ").append(bind.apply(selection.classIds()));
        if(selection.objectIds()!=null)sql.append(" AND ").append(variable).append(".id IN ").append(bind.apply(List.copyOf(selection.objectIds())));
    }
    private void collectRequiredEqualities(Expr expr,Map<Field,Object> filters) {
        if(expr instanceof Logic logic&&logic.op().equals("AND")) {
            collectRequiredEqualities(logic.left(),filters);
            collectRequiredEqualities(logic.right(),filters);
        }else if(expr instanceof Parts parts&&parts.items().size()==3&&parts.items().getFirst() instanceof Ref ref
                &&parts.items().get(1).equals(new Syntax("="))){
            Field field=descriptor(ref);
            Expr operand=parts.items().getLast();
            Object value=operand instanceof Literal l?l.value():operand instanceof Parameter p?parameter(p):null;
            if(field!=null&&field.type().equals("String")&&value instanceof String)filters.putIfAbsent(field,value);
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
    private Object parameter(Parameter p) {
        used.add(p.name());
        if(!input.containsKey(p.name()))throw invalid("Missing query parameter: "+p.name());
        return input.get(p.name());
    }
    private Object nativeParameter(Object value) {
        check.run();
        if(value==null||value instanceof String||value instanceof Boolean||value instanceof Number||
            value instanceof java.time.temporal.Temporal||value instanceof java.time.temporal.TemporalAmount||
            value instanceof org.neo4j.graphdb.spatial.Point)return value;
        if(value instanceof List<?> list)return list.stream().map(this::nativeParameter).toList();
        if(value instanceof Map<?,?>){
            var result=new LinkedHashMap<String,Object>();
            ValueCodec.map(value).forEach((key,item)->result.put(key,nativeParameter(item)));
            return result;
        }
        throw invalid("Expected a native value parameter");
    }
    private Object typed(Object value,String type) {
        if(value==null)return null;
        if(value instanceof String&&Set.of("Date","Time","DateTime","LocalTime","LocalDateTime").contains(type)
            ||value instanceof Map<?,?> map&&(Set.of("Point","Duration","DGeometry","DResource").contains(type)
                ||type.equals("List")&&map.containsKey("itemType")
                ||type.equals("DDict")&&map.values().stream().allMatch(v->v instanceof Map<?,?> m&&m.containsKey("type")&&m.containsKey("value"))))
            return ValueCodec.nativeValue(type,ValueCodec.normalize(type,value));
        return nativeParameter(value);
    }
    private String data(Object value) {
        String key="v"+count++;
        parameters.put(key,value);
        return "$"+key;
    }
    private Field descriptor(Ref ref) {
        Ref alias=scalars.get(ref.selector().name());
        if(ref.objectOnly())return alias==null?null:field(alias);
        return alias==null||ref.selector().equals(alias.selector())?field(ref):null;
    }
    private String render(Expr expr) {
        check.run();
        if(expr instanceof Syntax s)return s.text();
        if(expr instanceof Literal l)return data(l.value());
        if(expr instanceof Parameter p)return data(nativeParameter(parameter(p)));
        if(expr instanceof Property property)return "."+quotedKey(property.key());
        if(expr instanceof Ref ref){
            Field field=descriptor(ref);
            if(field==null&&ref.field()!=null)
                return "row."+field(scalars.get(ref.selector().name())).variable()+"."+quotedKey(ref.field());
            return "row."+(field==null?binding(reference(ref.selector())):field.variable());
        }
        if(expr instanceof Missing missing){
            Field field=descriptor(missing.ref());
            if(field==null)throw invalid("IS MISSING requires a Descriptor");
            return "(row."+field.variable()+"Present = "+missing.negated()+")";
        }
        if(expr instanceof Logic logic){
            if(logic.op().equals("NOT"))return "(NOT "+predicate(logic.left())+")";
            return "("+predicate(logic.left())+" "+logic.op()+" "+predicate(logic.right())+")";
        }
        if(expr instanceof Relation relation)return relations.computeIfAbsent(relation,k->"r"+relations.size());
        if(expr instanceof Related related)return related(related);
        List<Expr> items=((Parts)expr).items();
        if(items.size()==3&&items.get(1) instanceof Syntax op&&Set.of("=","<>","<",">","<=",">=","IN").contains(op.text())){
            int index=items.getFirst() instanceof Ref?0:2;
            if(items.get(index) instanceof Ref ref&&items.get(2-index) instanceof Parameter p&&
                (index==0||!op.text().equals("IN"))){
                Field field=descriptor(ref);
                if(field!=null){
                    boolean list=op.text().equals("IN");
                    String type=field.type(),usage=type+(list?"[]":"");
                    String previous=parameterTypes.putIfAbsent(p.name(),usage);
                    if(previous!=null&&!previous.equals(usage))throw typeError("Parameter used with incompatible types");
                    Object value=parameter(p);
                    String bound=data(list&&value instanceof List<?> values?
                        values.stream().map(v->typed(v,type)).toList():typed(value,type));
                    return index==0?render(ref)+" "+op.text()+" "+bound:bound+" "+op.text()+" "+render(ref);
                }
            }
        }
        return items.stream().map(this::render).collect(java.util.stream.Collectors.joining(" "));
    }
    private String related(Related related) {
        String label=related.label().equals("*")?null:data(related.label());
        if(related.left() instanceof Ref ref&&ref.equals(related.right())&&ref.objectOnly()
                &&ref.selector().name()!=null&&!scalars.containsKey(ref.selector().name())
                &&!aliases.containsKey(reference(ref.selector()))) {
            String current=binding(ref.selector());
            var partner=new StringBuilder("EXISTS {");
            appendMembership(partner,"b",plan.bindings.get(current),this::data);
            // Reverse the entire path for incoming matches, never individual hops.
            return "("+partner+path("a","b",1,related.max(),1,label)+" AND a.id=row."+current+" } OR "+
                partner+path("a","b",1,related.max(),-1,label)+" AND a.id=row."+current+" })";
        }
        String left=render(related.left()),right=render(related.right());
        String match="MATCH (scope:Namespace {id:$namespaceId})"+path("a","b",1,related.max(),1,label);
        // List addition lifts a UUID to a singleton and leaves a list intact. Evaluate each side once.
        return "all(pair IN [[coalesce([] + ("+left+"), []), coalesce([] + ("+right+"), [])]] WHERE "+
            "size(pair[0]) > 0 AND size(pair[1]) > 0 AND "+
            coverage(0,match)+" AND "+coverage(1,match)+")";
    }
    private String coverage(int side,String match) {
        String a=side==0?"a":"b",b=side==0?"b":"a";
        return "all(member IN pair["+side+"] WHERE EXISTS { "+match+
            " AND "+a+".id = member AND "+b+".id IN pair["+(1-side)+"] })";
    }
    private String outer(Selector ref){return variables.get(reference(ref));}
    private String endpoint(Selector ref,Map<Selector,String> locals) {
        String variable=outer(ref);
        return variable!=null?variable:locals.computeIfAbsent(ref,k->"e"+count++);
    }
    private String relation(Relation r) {
        var locals=new LinkedHashMap<Selector,String>();
        String a=endpoint(r.left(),locals),b=endpoint(r.right(),locals);
        var s=new StringBuilder("EXISTS {");
        if(locals.isEmpty())s.append(" MATCH (scope:Namespace {id:$namespaceId})");
        locals.forEach((ref,variable)->appendMembership(s,variable,selection(ref,resolve(ref).values()),this::data));
        s.append(path(a,b,r.min(),r.max(),r.direction(),r.label()==null?null:data(r.label())));
        if(!locals.containsKey(r.left()))s.append(" AND ").append(a).append(".id=row.").append(a);
        if(!a.equals(b)&&!locals.containsKey(r.right()))s.append(" AND ").append(b).append(".id=row.").append(b);
        return s+" }";
    }
    private String path(String a,String b,int min,int max,int direction,String label) {
        String left=direction<0?"<-":"-",right=direction>0?"->":"-";
        var s=new StringBuilder();
        s.append(" MATCH p=(").append(a).append(")").append(left)
            .append("[:RELATED_TO*").append(min).append("..").append(max).append("]")
            .append(right).append("(").append(b).append(")")
            .append(" WHERE all(x IN nodes(p) WHERE x:Object AND x:DepositLive AND x.namespaceId=$namespaceId")
            .append(" AND EXISTS { MATCH (scope)-[:CONTAINS]->(x)-[:MEMBER_OF {namespaceId:$namespaceId}]->")
            .append("(:Class:DepositLive {namespaceId:$namespaceId})<-[:CONTAINS]-(scope) })")
            .append(" AND all(e IN relationships(p) WHERE e.namespaceId=$namespaceId");
        if(label!=null)s.append(" AND e.label=").append(label);
        return s.append(")").toString();
    }
    private String object(Expr e){
        if(e instanceof Parts p&&p.items().size()==3&&p.items().getFirst().equals(new Syntax("["))
                &&p.items().getLast().equals(new Syntax("]")))e=p.items().get(1);
        return e instanceof Ref r&&r.objectOnly()&&!scalars.containsKey(r.selector().name())?outer(r.selector()):null;
    }
    private String predicate(Expr expr) {
        String text=render(expr);
        predicates.put(expr,text);
        return text;
    }
    // Keep scalar subtrees intact. Only logical ancestors of a connection need branch choices.
    private boolean collectLinks(Expr term,Map<Expr,Link> links) {
        check.run();
        if(term instanceof Logic logic) {
            boolean left=collectLinks(logic.left(),links);
            boolean right=logic.right()!=null&&collectLinks(logic.right(),links);
            if(left||right)links.put(term,null);
            return left||right;
        }
        String a,b,label;
        int min=1,max,direction=1;
        if(term instanceof Relation r) {
            a=outer(r.left());b=outer(r.right());
            label=r.label();min=r.min();max=r.max();direction=r.direction();
        }else if(term instanceof Related r) {
            a=object(r.left());b=object(r.right());
            label=r.label().equals("*")?null:r.label();max=r.max();
        }else return false;
        if(a==null||b==null||a.equals(b))return false;
        // For two singleton sets the directed path is also the two-sided coverage witness.
        String pattern=path(a,b,min,max,direction,label==null?null:data(label));
        links.put(term,new Link(a,b,expandPath(a,b,pattern),expandPath(b,a,pattern)));
        return true;
    }
    private String expandPath(String start,String end,String pattern) {
        var sql=new StringBuilder("CYPHER 25 WITH $start AS ").append(start)
            .append(" MATCH (scope:Namespace {id:$namespaceId})").append(pattern);
        appendMembership(sql,end,plan.bindings.get(end),this::data);
        return sql+" RETURN DISTINCT "+end+", nodes(p)[1..-1] AS via";
    }

    // A branch requests true or false from each of its terms. Unselected terms are absent.
    // Cypher evaluates the terms (including null); only positive links drive graph expansion.
    private Function<Boolean,Stream<Branch>> choices(Expr expr,Map<Expr,Link> links,List<String> guards) {
        check.run();
        if(expr instanceof Logic logic&&links.containsKey(expr)) {
            var left=choices(logic.left(),links,guards);
            if(logic.op().equals("NOT"))return negative->left.apply(!negative);
            var right=choices(logic.right(),links,guards);
            // XOR needs opposite truth values, negated XOR needs equal ones.
            if(logic.op().equals("XOR"))return negative->Stream.of(false,true).flatMap(n->
                left.apply(n).flatMap(a->right.apply(negative?n:!n).map(b->combine(a,b))));
            return negative->logic.op().equals(negative?"AND":"OR")
                ?Stream.concat(left.apply(negative),right.apply(negative))
                :left.apply(negative).flatMap(a->right.apply(negative).map(b->combine(a,b)));
        }
        String key="t"+guards.size();
        guards.add("(CASE WHEN row."+key+" IS NULL THEN true ELSE ("+predicates.get(expr)+") XOR row."+key+" END)");
        Link link=links.get(expr);
        return negative->Stream.of(new Branch(link==null||negative?List.of():List.of(link),Map.of(key,negative)));
    }
    private Branch combine(Branch a,Branch b) {
        check.run();
        var links=new ArrayList<>(a.links());
        links.addAll(b.links());
        var terms=new HashMap<>(a.terms());
        terms.putAll(b.terms());
        return new Branch(links,terms);
    }
    public static boolean comparable(String type){return !Set.of("List","DDict","Point","DGeometry","DResource").contains(type);}
    public static RuntimeException typeError(String message){return ExceptionHandler.fail("TYPE_CONFLICT",message);}
}
