package deposit.service.query;

import deposit.common.*;
import deposit.common.QueryContracts.Binding;
import deposit.common.QueryContracts.Cell;
import deposit.repository.GetQueryRepository;
import java.util.*;
import java.util.stream.*;
import org.neo4j.graphdb.Node;
import static deposit.service.query.QueryTranslator.*;
import static deposit.service.query.QueryValues.*;

/** Typed operations shared by native streams and portable pages. */
public final class QueryExecution {
    public record Row(List<Cell> cells,List<String> ids,String groupKey,Map<Node,Object> decodedDescriptors) {}
    private final QueryPlan plan;private final Runnable check;
    private final GetQueryRepository repository;
    public QueryExecution(QueryPlan plan,GetQueryRepository repository,Runnable check){
        this.plan=plan;this.repository=repository;this.check=check;
    }
    public Stream<Row> execute(Stream<Binding> input,long offset){
        boolean skipBindings=!plan.grouped()&&!plan.collect&&!plan.parsed.distinct()&&plan.order.isEmpty();
        Stream<Binding> filtered=afterOffset(input.peek(b->check.run()),skipBindings?offset:0);
        Stream<Row> rows;
        if(plan.grouped())rows=grouped(filtered);
        else{
            if(plan.collect&&plan.projections.getFirst().type()==null){
                // Dynamic metadata must be known before even the first page is returned.
                List<Binding> all;
                try(filtered){all=filtered.toList();}
                resolveTypes(all.stream().map(Binding::raw).toList());
                rows=all.stream().map(this::project);
            }else rows=filtered.map(this::project);
            if(plan.collect)rows=rows.filter(r->r.cells.getFirst().value()!=null);
        }
        if(plan.parsed.distinct()||plan.collect&&plan.projections.getFirst().item().distinct()){var seen=new HashSet<String>();rows=rows.filter(r->{check.run();return seen.add(key(r.cells));});}
        if(!plan.order.isEmpty())rows=rows.sorted(this::compareRows);
        return afterOffset(rows.peek(r->check.run()),skipBindings?0:offset);
    }
    private Row project(Binding binding){
        var cells=new ArrayList<Cell>();
        for(Projection p:plan.projections){
            if(plan.collect&&p.field()==null)cells.add(new Cell(p.type(),portable(p.type(),binding.raw().get("a0")),true));
            else cells.add(cell(p,binding));
        }
        return new Row(cells,binding.ids(),null,binding.decodedDescriptors());
    }
    private String groupKey(Binding binding){
        var keys=new ArrayList<Cell>();
        if(plan.groups.isEmpty()){
            for(Projection p:plan.projections)if(p.item().function()==null)keys.add(cell(p,binding));
        }else for(GroupKey group:plan.groups){
            keys.add(group.field()==null?object(binding,group.binding()):binding.cell(group.field()));
        }
        return key(keys);
    }
    private Stream<Row> grouped(Stream<Binding> filtered){
        // Repository order is the complete UUID tuple order. Keep a single coherent representative.
        var representatives=new TreeMap<String,Binding>();
        var arguments=new ArrayList<Map<String,Object>>();
        if(plan.global()){
            representatives.put("",null);
            try(filtered){filtered.forEach(binding->arguments.add(binding.raw()));}
        }else try(filtered){
            filtered.forEach(binding->{
                String key=groupKey(binding);
                representatives.putIfAbsent(key,binding);
                if(plan.aggregate){
                    var row=new HashMap<>(binding.raw());
                    row.put("g",key);
                    arguments.add(row);
                }
            });
        }
        resolveTypes(arguments);
        Map<String,Map<String,Object>> results=plan.aggregate?repository.aggregate(plan.aggregation,arguments,check):Map.of();
        return representatives.entrySet().stream().map(entry->{
            check.run();
            var cells=new ArrayList<Cell>();
            for(Projection p:plan.projections){
                String fn=p.item().function();
                if(fn==null)cells.add(cell(p,entry.getValue()));
                else{
                    Object value=results.get(entry.getKey()).get("a"+cells.size());
                    // Cypher widens overflowing integer sums to Float. Deposit requires an exact Integer.
                    if(fn.equals("SUM")&&p.type().equals("Integer")&&value instanceof Double)
                        throw ExceptionHandler.fail("LIMIT_EXCEEDED","Integer aggregate overflow");
                    if(fn.equals("STDEV")&&value==null)value=0.0;
                    cells.add(new Cell(p.type(),portable(p.type(),value),true));
                }
            }
            Binding representative=entry.getValue();
            return new Row(cells,representative==null?List.of():representative.ids(),entry.getKey(),
                representative==null?Map.of():representative.decodedDescriptors());
        });
    }
    private void resolveTypes(List<Map<String,Object>> arguments){
        for(int i=0;i<plan.projections.size();i++){
            Projection p=plan.projections.get(i);
            String fn=p.item().function();
            if(fn==null||fn.equals("COUNT")||p.field()!=null)continue;
            String type=p.type();
            boolean numeric=Set.of("SUM","AVG","STDEV","PERCENTILE").contains(fn);
            if(type!=null&&!numeric)continue;
            for(var row:arguments){
                check.run();
                Object value=row.get("a"+i);
                if(numeric&&value!=null&&!(value instanceof Number))throw typeError("Numeric aggregate requires numeric values");
                if(p.type()==null)type=mergeType(type,value);
            }
            if(type==null)throw typeError("Cannot determine aggregate result type");
            if(!comparable(type)&&(!plan.collect||plan.order.contains(i)))throw typeError("Value is not orderable");
            if(p.type()==null)plan.projections.set(i,new Projection(p.item(),null,null,null,p.name(),type));
        }
    }
    private <T> Stream<T> afterOffset(Stream<T> source,long offset) {
        if(offset==0)return source;
        var iterator=source.iterator();
        try {
            for(long i=0;i<offset;i++) {
                check.run();
                if(!iterator.hasNext())throw ExceptionHandler.fail("VALIDATION_FAILED","Invalid cursor offset");
                iterator.next();
            }
        } catch(RuntimeException failure) {
            source.close();
            throw failure;
        }
        return StreamSupport.stream(Spliterators.spliteratorUnknownSize(iterator,Spliterator.ORDERED),false).onClose(source::close);
    }
    private int compareRows(Row a,Row b){check.run();for(int i=0;i<plan.order.size();i++){int index=plan.order.get(i);Cell x=a.cells.get(index),y=b.cells.get(index);int cmp=compare(x.type(),x.value(),y.value());if(cmp!=0){if(x.value()!=null&&y.value()!=null&&plan.parsed.order().get(i).descending())cmp=-cmp;return cmp;}}
        if(a.groupKey!=null)return a.groupKey.compareTo(b.groupKey);for(int i=0;i<a.ids.size();i++){int c=Comparator.<String>nullsLast(Comparator.naturalOrder()).compare(a.ids.get(i),b.ids.get(i));if(c!=0)return c;}return 0;}
    private Cell cell(Projection p,Binding b){
        if(p.classId()!=null&&!p.classId().equals(b.classes().get(p.binding())))
            return new Cell(p.type(),null,false,false);
        if(p.field()!=null)return b.cell(p.field());
        return object(b,p.binding());
    }
    private Cell object(Binding b,String binding){
        var object=b.objects().get(binding);
        return new Cell("Object",object,object!=null);
    }
}
