package deposit.service.query;

import deposit.common.*;
import deposit.common.QueryContracts.Cell;
import deposit.repository.CoreRepository;
import java.time.*;
import java.util.*;
import org.neo4j.graphdb.Node;
import org.neo4j.values.storable.Values;

/** Equality and total ordering are separate: structured values have no public order. */
public final class QueryValues {
    private QueryValues(){}
    static String nativeType(Object value){
        return switch(value){
            case null -> null;
            case Long l -> "Integer";
            case Integer i -> "Integer";
            case Double d -> "Float";
            case Float f -> "Float";
            case String s -> "String";
            case Boolean b -> "Boolean";
            case LocalDate d -> "Date";
            case OffsetTime t -> "Time";
            case LocalTime t -> "LocalTime";
            case ZonedDateTime t -> "DateTime";
            case OffsetDateTime t -> "DateTime";
            case LocalDateTime t -> "LocalDateTime";
            case java.time.temporal.TemporalAmount d -> "Duration";
            case org.neo4j.graphdb.spatial.Point p -> "Point";
            case List<?> l -> "List";
            case Map<?,?> m -> "DDict";
            default -> throw QueryTranslator.typeError("Unsupported aggregate result type");
        };
    }
    static String mergeType(String type,Object value){
        if(value==null)return type;
        String next=nativeType(value);
        if(type==null||type.equals(next))return next;
        if(value instanceof Number&&(type.equals("Integer")||type.equals("Float")))return "Float";
        throw QueryTranslator.typeError("Incompatible aggregate result types");
    }
    static Object portable(String type,Object value){
        if(value==null)return null;
        if(value instanceof Double number&&!Double.isFinite(number))
            throw ExceptionHandler.fail("LIMIT_EXCEEDED","Aggregate overflow or nonfinite result");
        if(type.equals("List")&&value instanceof List<?> list){
            String element=null;
            for(Object item:list)element=mergeType(element,item);
            if(element==null)throw QueryTranslator.typeError("Unknown list element type");
            var items=new ArrayList<Object>();
            for(Object item:list)items.add(portable(element,item));
            return Json.map("itemType",element,"items",items);
        }
        if(type.equals("DDict")){
            var entries=new LinkedHashMap<String,Object>();
            ValueCodec.map(value).forEach((key,item)->{
                String entry=nativeType(item);
                if(entry==null)throw QueryTranslator.typeError("Unknown dictionary entry type");
                entries.put(key,Json.map("type",entry,"value",portable(entry,item)));
            });
            return entries;
        }
        return ValueCodec.normalize(type,ValueCodec.decode(type,value));
    }
    public static Object identity(Object value){if(value instanceof Node n)return CoreRepository.id(n);if(value instanceof Map<?,?> m){var out=new TreeMap<String,Object>();m.forEach((k,v)->out.put((String)k,identity(v)));return out;}if(value instanceof List<?> l)return l.stream().map(QueryValues::identity).toList();if(value instanceof Double d&&d==0)return 0.0;return value;}
    public static String key(Cell cell){return Json.write(Json.map("type",cell.type(),"value",identity(cell.value()),"presence",cell.present()));}
    public static String key(List<Cell> cells){return Json.write(cells.stream().map(QueryValues::key).toList());}
    @SuppressWarnings({"rawtypes","unchecked"}) public static int compare(String type,Object a,Object b){
        if(a==null||b==null)return a==b?0:a==null?1:-1;
        if(type.equals("Object"))return CoreRepository.id((Node)a).compareTo(CoreRepository.id((Node)b));
        if(Set.of("String","Integer","Float","Boolean").contains(type))return ((Comparable)a).compareTo(b);
        if(!QueryTranslator.comparable(type))throw QueryTranslator.typeError("Value is not orderable");
        return Values.COMPARATOR.compare(Values.of(ValueCodec.storage(type,a)),Values.of(ValueCodec.storage(type,b)));
    }
}
