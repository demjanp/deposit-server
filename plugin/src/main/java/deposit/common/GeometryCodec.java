package deposit.common;

import java.util.*;
import java.util.regex.*;
import org.locationtech.jts.geom.*;
import org.locationtech.jts.io.*;
import org.locationtech.jts.operation.valid.IsValidOp;

/** Pure validation and lossless canonical encoding; never touches storage. */
public final class GeometryCodec {
    private static final Set<String> TYPES=Set.of("Point","LineString","Polygon","MultiPoint","MultiLineString","MultiPolygon");
    private static final Pattern WKT_HEADER=Pattern.compile("(?is)^([a-z]+)\\s*(Z)?\\s*(\\(.*\\))$");
    private static final Pattern WKT_TYPE=Pattern.compile("(?i)^[a-z]+");
    private GeometryCodec() {}
    public static Map<String,Object> normalize(Object value) {
        var m=ValueCodec.map(value);
        if(!Set.of("wkt","srid","verticalSrid","axisOrder","dimensions").containsAll(m.keySet()))invalid();
        try {
            var parsed=parse(m.get("wkt"));
            int dimensions=parsed.dimensions();
            if(!Objects.equals(dimensions==3?"xyz":"xy",m.get("axisOrder"))
                    ||!(m.get("dimensions") instanceof Number n)||n.doubleValue()!=dimensions)invalid();
            return metadata(parsed,m.get("srid"),m.get("verticalSrid"));
        } catch(ExceptionHandler.DepositException e) {throw e;} catch(Exception e) {throw ExceptionHandler.fail("VALIDATION_FAILED","Invalid geometry");}
    }
    public static Map<String,Object> fromWkt(Object input,Object srid,Object vertical) {
        try {
            var parsed=parse(input);
            var result=metadata(parsed,srid,vertical);
            result.put("geometryType",parsed.geometry().getGeometryType());
            result.put("coordinates",coordinates(parsed.geometry(),parsed.dimensions()));
            return result;
        } catch(ExceptionHandler.DepositException e) {throw e;} catch(Exception e) {throw ExceptionHandler.fail("VALIDATION_FAILED","Invalid geometry");}
    }

    private static Map<String,Object> metadata(Parsed parsed,Object srid,Object vertical) {
        int dimensions=parsed.dimensions();
        return Json.map("wkt",new WKTWriter(dimensions).write(parsed.geometry()),"srid",srid(srid),
            "verticalSrid",srid(vertical),"axisOrder",dimensions==3?"xyz":"xy","dimensions",(long)dimensions);
    }

    /** Validate portable descriptor metadata and return the parsed geometry type. */
    public static String validateMetadata(Map<String,Object> value) {
        try {
            if(!Set.of("wkt","srid","verticalSrid","axisOrder","dimensions").containsAll(value.keySet()))invalid();
            var parsed=parse(value.get("wkt"));
            int dimensions=parsed.dimensions();
            if(!Objects.equals(dimensions==3?"xyz":"xy",value.get("axisOrder"))
                    || !(value.get("dimensions") instanceof Number n) || n.doubleValue()!=dimensions)invalid();
            srid(value.get("srid"));
            srid(value.get("verticalSrid"));
            return parsed.geometry().getGeometryType();
        } catch(ExceptionHandler.DepositException e) {throw e;} catch(Exception e) {throw ExceptionHandler.fail("VALIDATION_FAILED","Invalid geometry");}
    }

    /** Read the type of WKT from a package whose geometry metadata was already validated. */
    public static String verifiedType(String wkt) {
        Matcher header=WKT_TYPE.matcher(wkt.stripLeading());
        if(header.find()) {
            String name=header.group();
            for(String type:TYPES)if(type.equalsIgnoreCase(name))return type;
        }
        invalid();
        return null;
    }

    private record Parsed(Geometry geometry,int dimensions) {}

    private static Parsed parse(Object input) throws ParseException {
        if(!(input instanceof String))invalid();String wkt=((String)input).strip();
        Matcher header=WKT_HEADER.matcher(wkt);
        if(!header.matches())invalid();
        int dimensions=header.group(2)==null?2:3,depth=0;
        String body=header.group(3);
        for(int i=0;i<body.length();i++) {char ch=body.charAt(i);if(ch=='(')depth++;if(ch==')')depth--;if(depth<0||(depth==0&&i<body.length()-1))invalid();}
        if(depth!=0)invalid();
        WKTReader reader=new WKTReader();reader.setIsOldJtsCoordinateSyntaxAllowed(false);
        Geometry g=reader.read(wkt);
        validate(g,dimensions);
        return new Parsed(g,dimensions);
    }
    private static Object srid(Object value) {if(value==null)return null;if(!(value instanceof Long||value instanceof Integer))invalid();return ((Number)value).longValue();}
    public static Map<String,Object> fromCoordinates(Object type,Object coordinates,Object srid,Object vertical) {
        if(!(type instanceof String t)||!TYPES.contains(t))invalid();
        String t=(String)type;int rank=switch(t) {case "Point"->0;case "LineString","MultiPoint"->1;case "Polygon","MultiLineString"->2;default->3;};
        int[] dimension={0};String body=coordinateText(coordinates,rank,dimension);
        return fromWkt(t.toUpperCase(Locale.ROOT)+(dimension[0]==3?" Z ":" ")+(rank==0?"("+body+")":body),srid,vertical);
    }
    private static String coordinateText(Object value,int rank,int[] dimension) {
        if(!(value instanceof List<?>))invalid();List<?> values=(List<?>)value;if(values.isEmpty())invalid();
        var parts=new ArrayList<String>();
        if(rank==0) {
            if(values.size()!=2&&values.size()!=3)invalid();if(dimension[0]==0)dimension[0]=values.size();if(dimension[0]!=values.size())invalid();
            for(Object v:values) {if(!(v instanceof Number n)||!Double.isFinite(n.doubleValue()))invalid();parts.add(Double.toString(((Number)v).doubleValue()));}
            return String.join(" ",parts);
        }
        for(Object item:values)parts.add(coordinateText(item,rank-1,dimension));return "("+String.join(", ",parts)+")";
    }
    private static void validate(Geometry g,int dimensions) {
        if(!TYPES.contains(g.getGeometryType())||g.isEmpty()||!new IsValidOp(g).isValid())invalid();
        for(Coordinate p:g.getCoordinates())if(!Double.isFinite(p.x)||!Double.isFinite(p.y)||(dimensions==3?!Double.isFinite(p.getZ()):!Double.isNaN(p.getZ())))invalid();
        if(g instanceof GeometryCollection)for(int i=0;i<g.getNumGeometries();i++)validate(g.getGeometryN(i),dimensions);
    }
    private static List<Double> coordinate(Coordinate c,int d) {return d==3?List.of(c.x,c.y,c.getZ()):List.of(c.x,c.y);}
    private static Object coordinates(Geometry g,int d) {
        if(g instanceof Point p)return coordinate(p.getCoordinate(),d);
        if(g instanceof LineString l)return Arrays.stream(l.getCoordinates()).map(c->coordinate(c,d)).toList();
        var result=new ArrayList<Object>();
        if(g instanceof Polygon p) {result.add(coordinates(p.getExteriorRing(),d));for(int i=0;i<p.getNumInteriorRing();i++)result.add(coordinates(p.getInteriorRingN(i),d));}
        else for(int i=0;i<g.getNumGeometries();i++)result.add(coordinates(g.getGeometryN(i),d));
        return result;
    }
    private static void invalid() {throw ExceptionHandler.fail("VALIDATION_FAILED","Invalid or unsupported geometry");}
}
