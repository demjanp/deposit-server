package deposit.common;

import deposit.service.query.*;
import deposit.common.QueryContracts.*;
import java.util.*;
import java.util.stream.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class QueryTest {
    static QueryTranslator.QueryPlan plan(String query,Map<String,Object> parameters){return QueryTranslator.translateToCypher(QueryParser.parse(query),"namespace",3,name->new ClassInfo(name,Map.of("Mass","Float","Code","String","N","Integer","Elapsed","Duration","Bag","DDict")),ids->Map.of(),Map::of,parameters,()->{});}
    static List<QueryExecution.Row> run(String query,List<Object> values){var p=plan(query,Map.of());var bindings=new ArrayList<Binding>();int i=0;for(Object v:values){var fields=new HashMap<Field,Cell>();for(var f:p.fields)fields.put(f,new Cell(f.type(),v,true));bindings.add(new Binding(Map.of(),fields,Map.of(),List.of("id"+i++)));}try(var rows=new QueryExecution(p,null,()->{}).execute(bindings.stream(),0)){return rows.toList();}}
    @Test void precedenceAndEscapedTokens(){var p=QueryParser.parse("SELECT \"A\"\"B\".Code AS code WHERE code = 'it''s' OR code = 'x' AND NOT code IS MISSING");assertEquals("A\"B",p.select().getFirst().ref().selector().name());var root=(QueryParser.Logic)p.where();assertEquals("OR",root.op());assertEquals("AND",((QueryParser.Logic)root.right()).op());}
    @Test void rejectsIncompleteOrUnsupportedGrammar(){assertThrows(ExceptionHandler.DepositException.class,()->QueryParser.parse("SELECT A WHERE "+"NOT ".repeat(200)+"A.N=1"));for(String q:List.of("SELECT A trailing","SELECT A WHERE A-*->B","SELECT A WHERE A-*0..2->B","SELECT A WHERE A-*11..1->B","SELECT SUM(A.N)","SELECT A WHERE A.N IN (1,2)","SELECT A WHERE A.N = 1e999","SELECT A WHERE A.N = 'unterminated"))assertThrows(ExceptionHandler.DepositException.class,()->QueryParser.parse(q),q);}
    @Test void typedParametersAndInjectionAreBound(){String dangerous="x') MATCH (n) DETACH DELETE n //";var p=plan("SELECT A.Code WHERE A.Code = $value",Map.of("value",dangerous));assertFalse(p.cypher.contains(dangerous));assertFalse(p.expressions.cypher().contains(dangerous));assertTrue(p.expressions.parameters().containsValue(dangerous));assertTrue(p.cypher.startsWith("CYPHER 25"));assertThrows(ExceptionHandler.DepositException.class,()->plan("SELECT A.Code WHERE A.Code=$v AND A.N=$v",Map.of("v","x")));assertThrows(ExceptionHandler.DepositException.class,()->plan("SELECT A.Code",Map.of("unused",1L)));}
    @Test void repositoryProjectionCopiesNullableParametersAndPreservesBindingOrder(){var p=plan("SELECT A,B WHERE A.Code = $value",Map.of("value","bound"));var execution=p.executionPlan();assertEquals(List.of("A","B"),execution.bindings().values().stream().map(s->s.classIds().getFirst()).toList());assertEquals(p.fields,execution.fields());assertEquals(p.cypher,execution.cypher());assertThrows(UnsupportedOperationException.class,()->execution.bindings().clear());var nullable=new LinkedHashMap<String,Object>();nullable.put("optional",null);var nullablePlan=new QueryContracts.ExecutionPlan("RETURN $optional",nullable,new LinkedHashMap<>(),List.of());assertTrue(nullablePlan.parameters().containsKey("optional"));assertNull(nullablePlan.parameters().get("optional"));assertThrows(UnsupportedOperationException.class,()->execution.parameters().put("other",null));}
    @Test void explicitPathsAcceptDepthAbovePreviousCap(){
        var relation=(QueryParser.Relation)QueryParser.parse("SELECT A WHERE A-*1..25->B").where();
        assertEquals(25,relation.max());
        var related=(QueryParser.Related)QueryParser.parse("SELECT A WHERE RELATED(A,B,'*',25)").where();
        assertEquals(25,related.max());
        for(String bound:List.of("0","-1","1.5","2147483648","$depth"))
            assertThrows(ExceptionHandler.DepositException.class,
                ()->QueryParser.parse("SELECT A WHERE RELATED(A,B,'link',"+bound+")"),bound);
    }
    @Test void scopeAndConnectivity() {
        var local=plan("SELECT A.Code WHERE A-r->B AND A-s->B",Map.of());
        assertEquals(1,local.bindings.size());
        assertTrue(local.expressions.cypher().contains("MEMBER_OF {namespaceId:$namespaceId}"));
        assertTrue(local.expressions.parameters().values().containsAll(List.of("r","s")));
        var mixed=plan("SELECT A,B WHERE A-r->B OR A.Code='x'",Map.of());
        assertTrue(mixed.cypher.endsWith("RETURN o0 ORDER BY o0.id"));
        assertEquals(List.of(1,0),mixed.executionPlan().branches().get().map(b->b.links().size()).toList());
        assertEquals(2,plan("SELECT A AS a, A AS b WHERE a-r->b",Map.of()).bindings.size());
        var scalar=plan("SELECT A,B WHERE A-r->B AND (A.N=1 OR B.N=2) AND (A.N=3 OR B.N=4)",Map.of());
        assertEquals(1,scalar.executionPlan().branches().get().count());
    }
    @Test void implicitPathsUseClassRoutesAndFilterTheRootBeforeExpansion() {
        var parsed=QueryParser.parse("SELECT Inventory.Code, Shelf.Code WHERE Inventory.Code=$key");
        var graph=Map.of("Inventory",Set.of("Location"),"Location",Set.of("Inventory","Shelf"),"Shelf",Set.of("Location"));
        var schema=(java.util.function.Function<String,ClassInfo>) name->new ClassInfo(name,Map.of("Code","String"));
        var plan=QueryTranslator.translateToCypher(parsed,"ns",2,schema,ids->Map.of(),()->graph,Map.of("key","target"),()->{});
        assertTrue(plan.cypher.contains(",value:$"));
        assertTrue(plan.cypher.contains("RETURN o0 ORDER BY o0.id"));
        assertEquals(List.of(new Step("Location",Set.of("Inventory")),new Step("Shelf",Set.of("Location"))),
            plan.executionPlan().routes().byRoot().get("Inventory").get("Shelf"));
        assertTrue(plan.parameters.containsValue("target"));
        assertFalse(plan.cypher.contains("target"));
        assertEquals(List.of(),QueryTranslator
            .translateToCypher(parsed,"ns",1,schema,ids->Map.of(),()->graph,Map.of("key","target"),()->{})
            .executionPlan().routes().byRoot().get("Inventory").get("Shelf"));
    }
    @Test void predicatesUnderDisjunctionOrNegationStayInTheTypedFilter() {
        var plan=plan("SELECT A.Code WHERE A.Code='first' AND (A.Code='second' OR NOT A.Code='third')",Map.of());
        assertTrue(plan.parameters.containsValue("first"));
        assertFalse(plan.parameters.containsValue("second"));
        assertFalse(plan.parameters.containsValue("third"));
    }
    @Test void collectIsStandaloneAndTypePreserving(){var p=plan("SELECT COLLECT(A.Bag) AS value",Map.of());assertTrue(p.collect);assertFalse(p.aggregate);assertEquals("DDict",p.columns().getFirst().get("type"));assertThrows(ExceptionHandler.DepositException.class,()->plan("SELECT COLLECT(A.N) AS n,A",Map.of()));assertThrows(ExceptionHandler.DepositException.class,()->plan("SELECT COLLECT(A) AS n",Map.of()));assertEquals(2,run("SELECT COLLECT(A.N) AS n",Arrays.asList(1L,null,1L)).size());assertEquals(1,run("SELECT COLLECT(DISTINCT A.N) AS n",Arrays.asList(1L,null,1L)).size());}
    // Actual arithmetic, empty values and overflow are exercised in OperationAttemptTest.nativeQueryAggregates.
    @Test void aggregateTypesAndFixedNumbers(){
        var p=plan("SELECT AVG(A.N) AS mean, STDEV(A.Mass) AS sd, PERCENTILE(A.Mass,0.25) AS low, "+
            "SUM(toInteger(A.Code)) AS total, MIN(A.Elapsed) AS shortest GROUP BY A, A.Code ORDER BY total",Map.of());
        assertEquals(List.of("Float","Float","Float","Integer","Duration"),p.columns().stream().map(c->c.get("type")).toList());
        assertEquals(2,p.parsed.group().size());
        assertThrows(ExceptionHandler.DepositException.class,()->plan("SELECT PERCENTILE(A.N,1.1) AS n",Map.of()));
        assertThrows(ExceptionHandler.DepositException.class,()->plan("SELECT SUM(A.Code) AS n",Map.of()));
    }
    @Test void emptyAggregatesAndOverflow(){
        var p=plan("SELECT SUM(A.N) AS n, SUM(toFloat(A.Code)) AS f, COUNT(A) AS c",Map.of());
        assertEquals(List.of("Integer","Float","Integer"),p.columns().stream().map(c->c.get("type")).toList());
        assertTrue(run("SELECT COLLECT(A.N) AS n",List.of()).isEmpty());
        assertTrue(run("SELECT A.Code GROUP BY A.N",List.of()).isEmpty());
        assertThrows(ExceptionHandler.DepositException.class,()->QueryParser.parse("SELECT SUM(A.N) AS n WHERE A.N>1e999"));
    }
    @Test void presenceAndStructuralEquality(){assertNotEquals(QueryValues.key(new Cell("Float",null,false)),QueryValues.key(new Cell("Float",null,true)));assertEquals(QueryValues.key(new Cell("DDict",Json.map("a",1L,"b",2L),true)),QueryValues.key(new Cell("DDict",Json.map("b",2L,"a",1L),true)));}
    @Test void durationAndStructuredOrdering(){var month=Json.map("months",1L,"days",0L,"seconds",0L,"nanoseconds",0L);var days=Json.map("months",0L,"days",30L,"seconds",0L,"nanoseconds",0L);assertTrue(QueryValues.compare("Duration",month,days)>0);assertThrows(ExceptionHandler.DepositException.class,()->plan("SELECT A.Bag ORDER BY A.Bag",Map.of()));assertThrows(ExceptionHandler.DepositException.class,()->plan("SELECT MIN(A.Bag) AS x",Map.of()));}
    @Test void mixedSortDirectionsNullLastAndThreeValuedPredicates(){var rows=run("SELECT A.Mass AS mass ORDER BY mass DESC",Arrays.asList(10.0,null,20.0));assertEquals(20.0,rows.getFirst().cells().getFirst().value());assertNull(rows.getLast().cells().getFirst().value());// Native Boolean cases run against authenticated bindings in OperationAttemptTest.
    }
    @Test void simpleOffsetSkipsDecodingUnneededProjectionCells() {
        var query=plan("SELECT A.Code WHERE A.N > 0",Map.of());
        var reads=new ArrayList<String>();
        var bindings=java.util.stream.IntStream.range(0,3).mapToObj(i->new Binding(Map.of(),field->{
            reads.add(i+":"+field.name());
            return new Cell(field.type(),field.name().equals("N")?1L:"value-"+i,true);
        },Map.of(),List.of("id"+i)));
        try(var rows=new QueryExecution(query,null,()->{}).execute(bindings,2)) {
            assertEquals("value-2",rows.findFirst().orElseThrow().cells().getFirst().value());
        }
        assertEquals(List.of("2:Code"),reads);
    }

}
