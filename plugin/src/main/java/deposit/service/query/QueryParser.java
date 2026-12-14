package deposit.service.query;

import deposit.common.ExceptionHandler;
import java.util.*;

/** Complete DQL grammar. Quoted names and literals are distinct token categories. */
public final class QueryParser {
    public record Selector(String name,Object ids) {
        public Selector(String name){this(name,null);}
    }
    public record Ref(Selector selector,String field,boolean allFields) implements Expr {
        public boolean objectOnly(){return field==null&&!allFields;}
    }
    public record Select(Ref ref,String function,boolean distinct,Double percentile,String alias,Expr argument) {}
    public record Order(Ref ref,boolean descending) {}
    public interface Expr {}
    public record Logic(String op,Expr left,Expr right) implements Expr {}
    public record Relation(Selector left,Selector right,String label,int min,int max,int direction) implements Expr {}
    public record Related(Expr left,Expr right,String label,int max) implements Expr {}
    public record Missing(Ref ref,boolean negated) implements Expr {}
    public record Parameter(String name) implements Expr {}
    public record Literal(Object value) implements Expr {}
    // Only grammar tokens and generated local names are emitted as syntax.
    record Syntax(String text) implements Expr {}
    record Parts(List<Expr> items) implements Expr {}
    record Property(String key) implements Expr {}
    public record ParsedQuery(boolean distinct,List<Select> select,Expr where,List<Ref> group,List<Order> order) {}
    private final Map<String,Syntax> locals=new HashMap<>();
    private int localCount;
    private static final Set<String> FUNCTIONS=Set.of(("""
        abs acos asin atan atan2 ceil ceiling cos cosh cot coth degrees e exp floor haversin isnan ln log log10
        pi radians rand round sign sin sinh sqrt tan tanh
        btrim char_length character_length charlength characterlength format left lower ltrim normalize replace
        reverse right rtrim split string.indexof string.join string.regexreplace substring tolower toupper trim upper
        coalesce isempty keys nullif properties randomuuid size length tostring tostringornull valuetype
        toboolean tobooleanornull tofloat tofloatornull tointeger tointegerornull
        tobooleanlist tofloatlist tointegerlist tostringlist head last range tail
        coll.distinct coll.flatten coll.indexof coll.insert coll.max coll.min coll.remove coll.sort
        point point.distance point.withinbbox distance timestamp duration duration.between duration.indays
        duration.inmonths duration.inseconds datetime.fromepoch datetime.fromepochmillis
        uuid uuid.leastsignificantbits uuid.mostsignificantbits vector.similarity.cosine vector.similarity.euclidean
        vector_dimension_count vector_distance vector_norm
        """).trim().split("\\s+"));
    private static final Set<String> TEMPORAL=Set.of("date","datetime","localdatetime","time","localtime");
    private static final Set<String> OPERATORS=Set.of("=","<>","!=","=~",">",">=","<","<=","IN","CONTAINS",
        "+","-","*","/","%","^","||");
    private record Token(String text,String kind,int offset) {}
    private final List<Token> tokens=new ArrayList<>(); private int at,depth;private final Runnable check;
    private QueryParser(String text,Runnable check) {
        this.check=check;
        for(int i=0;i<text.length();) {
            if((tokens.size()&63)==0)check.run();if(tokens.size()>8192)throw limit();char c=text.charAt(i);if(Character.isWhitespace(c)){i++;continue;}int start=i;
            if(c=='\''||c=='"'||c=='`') {char quote=c;var out=new StringBuilder();i++;boolean closed=false;
                while(i<text.length()){
                    if((i&1023)==0)check.run();
                    c=text.charAt(i++);
                    if(c==quote){
                        if(i<text.length()&&text.charAt(i)==quote){out.append(c);i++;}
                        else{closed=true;break;}
                    }else if(c=='\\'&&quote=='\''&&i<text.length()){
                        char escaped=text.charAt(i++);
                        if(escaped=='u'&&i+4<=text.length()){
                            try{out.append((char)Integer.parseInt(text,i,i+4,16));}
                            catch(NumberFormatException e){throw invalid("Invalid Unicode escape");}
                            i+=4;
                        }else{
                            int index="btnfr\\'\"".indexOf(escaped);
                            if(index<0)throw invalid("Invalid string escape");
                            out.append("\b\t\n\f\r\\'\"".charAt(index));
                        }
                    }else out.append(c);
                }
                if(!closed)throw invalid("Unterminated quoted token at "+start);tokens.add(new Token(out.toString(),quote=='`'?"backtick":quote=='"'?"name":"string",start));continue;}
            if(Character.isLetter(c)||c=='_'){i++;while(i<text.length()&&(Character.isLetterOrDigit(text.charAt(i))||text.charAt(i)=='_'))i++;tokens.add(new Token(text.substring(start,i),"id",start));continue;}
            if(Character.isDigit(c)){i++;while(i<text.length()&&Character.isDigit(text.charAt(i)))i++;
                if(i<text.length()&&text.charAt(i)=='.'&&(i+1>=text.length()||text.charAt(i+1)!='.')){i++;while(i<text.length()&&Character.isDigit(text.charAt(i)))i++;}
                if(i<text.length()&&(text.charAt(i)=='e'||text.charAt(i)=='E')){i++;if(i<text.length()&&(text.charAt(i)=='+'||text.charAt(i)=='-'))i++;int exp=i;while(i<text.length()&&Character.isDigit(text.charAt(i)))i++;if(i==exp)throw invalid("Invalid exponent");}
                tokens.add(new Token(text.substring(start,i),"number",start));continue;}
            String pair=i+1<text.length()?text.substring(i,i+2):"";
            if(Set.of("->","<-","..",">=","<=","<>","!=","=~","::","||").contains(pair)){tokens.add(new Token(pair,"symbol",i));i+=2;continue;}
            if(".,()[]{}:$*+-=<>/%^|".indexOf(c)<0)throw invalid("Unexpected character at "+i);
            tokens.add(new Token(String.valueOf(c),"symbol",i++));
        }tokens.add(new Token("<end>","end",text.length()));
    }
    public static ParsedQuery parse(String query){return parse(query,()->{});}
    public static ParsedQuery parse(String query,Runnable check){if(query==null||query.isBlank())throw invalid("query must not be empty");return new QueryParser(query,check).query();}
    private ParsedQuery query(){expect("SELECT");boolean distinct=take("DISTINCT");var select=new ArrayList<Select>();
        do {String fn=null,alias=null;boolean d=false;Double p=null;Ref ref;Expr argument=null;
            if(peek().kind.equals("id")&&Set.of("COUNT","SUM","AVG","MIN","MAX","STDEV","PERCENTILE","COLLECT").contains(peek().text)&&tokens.get(at+1).text.equals("(")){
                fn=next().text;expect("(");d=take("DISTINCT");argument=expression();ref=argument instanceof Ref r?r:null;if(take(","))p=number().doubleValue();expect(")");expect("AS");alias=alias();
                if(fn.equals("PERCENTILE")?(p==null||p<0||p>1):p!=null)throw invalid("Invalid aggregate argument");
            }else{ref=ref();if(take("AS"))alias=alias();}select.add(new Select(ref,fn,d,p,alias,argument));
        }while(take(","));Expr where=take("WHERE")?expression():null;
        var group=new ArrayList<Ref>();
        if(take("GROUP")){expect("BY");do{group.add(ref());}while(take(","));}
        var order=new ArrayList<Order>();if(take("ORDER")){expect("BY");do{Ref ref=ref();boolean desc=take("DESC");if(!desc)take("ASC");order.add(new Order(ref,desc));}while(take(","));}
        if(!peek().kind.equals("end"))throw invalid("Trailing query text at "+peek().offset);return new ParsedQuery(distinct,List.copyOf(select),where,List.copyOf(group),List.copyOf(order));}
    private Expr expression(){
        if(++depth>128)throw limit();
        try{return logical(0);}finally{depth--;}
    }
    private Expr logical(int level){
        if(level==3){
            if(keyword("NOT")){
                if(++depth>128)throw limit();
                try{return new Logic("NOT",logical(level),null);}finally{depth--;}
            }
            return scalar();
        }
        String op=List.of("OR","XOR","AND").get(level);
        var items=new ArrayList<Expr>();
        do{items.add(logical(level+1));}while(keyword(op));
        return combine(op,items,0,items.size());
    }
    private Expr combine(String op,List<Expr> items,int from,int to){
        if(to-from==1)return items.get(from);
        int middle=(from+to)/2;
        return new Logic(op,combine(op,items,from,middle),combine(op,items,middle,to));
    }
    private boolean keyword(String word){
        if(!peek().kind.equals("id")||!peek().text.equalsIgnoreCase(word))return false;
        next();
        return true;
    }
    private void require(String word){if(!keyword(word))throw invalid("Expected "+word);}
    private static Expr parts(List<Expr> items){return items.size()==1?items.getFirst():new Parts(items);}
    private Expr scalar(){
        var items=new ArrayList<Expr>();
        while(true){
            while(is("+")||is("-"))items.add(new Syntax(next().text));
            items.add(atom());
            while(true){
                if(take("."))items.add(new Property(identifier()));
                else if(take("[")){
                    items.add(new Syntax("["));
                    if(!is(".."))items.add(expression());
                    if(take("..")){
                        items.add(new Syntax(".."));
                        if(!is("]"))items.add(expression());
                    }
                    expect("]");
                    items.add(new Syntax("]"));
                }else if(keyword("IS")){
                    boolean neg=keyword("NOT");
                    if(take("MISSING")){
                        if(!(items.getLast() instanceof Ref ref))throw invalid("Expected Descriptor before IS MISSING");
                        items.set(items.size()-1,new Missing(ref,neg));
                    }else{
                        String op=neg?"IS NOT ":"IS ";
                        if(keyword("NULL"))op+="NULL";
                        else if(keyword("TYPED")||take("::"))op+=":: "+typeName();
                        else {
                            String form=normalForm();
                            require("NORMALIZED");
                            op+=form+" NORMALIZED";
                        }
                        items.add(new Syntax(op));
                    }
                }else if(take("::"))items.add(new Syntax(":: "+typeName()));
                else break;
            }
            String op=peek().text.toUpperCase(Locale.ROOT);
            if((peek().kind.equals("id")||peek().kind.equals("symbol"))&&OPERATORS.contains(op)){
                next();
                items.add(new Syntax(op.equals("!=")?"<>":op));
            }else if(take("<-")){
                items.add(new Syntax("< -"));
            }else if(keyword("STARTS")||keyword("ENDS")){
                require("WITH");
                items.add(new Syntax(tokens.get(at-2).text.toUpperCase(Locale.ROOT)+" WITH"));
            }else return parts(items);
        }
    }
    private String normalForm(){
        for(String form:List.of("NFC","NFKC","NFD","NFKD"))if(keyword(form))return form;
        return "";
    }
    private static final Set<String> TYPES=Set.of("ANY","NOTHING","NULL","BOOL","BOOLEAN","STRING","VARCHAR",
        "INT","INTEGER","SIGNED","FLOAT","DATE","LOCAL","ZONED","TIME","DATETIME","TIMESTAMP","DURATION",
        "POINT","LIST","ARRAY","MAP","PROPERTY","NODE","RELATIONSHIP","PATH","UUID","VECTOR");
    private String typeName(){
        if(++depth>128)throw limit();
        try{
            StringBuilder type=new StringBuilder();
            do{
                Token token=next();
                String name=token.text.toUpperCase(Locale.ROOT);
                if(!token.kind.equals("id")||!TYPES.contains(name))
                    throw invalid("Expected a Cypher type");
                type.append(name);
                if(name.equals("SIGNED")){require("INTEGER");type.append(" INTEGER");}
                if(name.equals("LOCAL")||name.equals("ZONED")){
                    if(keyword("TIME"))type.append(" TIME");
                    else {require("DATETIME");type.append(" DATETIME");}
                }
                if(keyword("VALUE"))type.append(" VALUE");
                if(Set.of("LIST","ARRAY","ANY").contains(name)&&take("<")){
                    type.append('<').append(typeName()).append('>');expect(">");
                }
                if(keyword("NOT")){require("NULL");type.append(" NOT NULL");}
                if(!is("|")||!TYPES.contains(tokens.get(at+1).text.toUpperCase(Locale.ROOT)))break;
                next();
                type.append(" | ");
            }while(true);
            return type.toString();
        }finally{depth--;}
    }
    static String quotedKey(String key){
        // Keep escaped backticks inside the identifier and prevent Unicode escape injection.
        return "`"+key.replace("\\","\\u005c").replace("`","``")+"`";
    }
    private Expr atom(){
        if(take("(")){Expr e=expression();expect(")");return e instanceof Parts?new Parts(List.of(new Syntax("("),e,new Syntax(")"))):e;}
        if(take("$"))return new Parameter(identifier());
        if(take("["))return collection("]");
        if(take("{")){
            var items=new ArrayList<Expr>();
            items.add(new Syntax("{"));
            if(!is("}"))do{
                if(items.size()>1)items.add(new Syntax(","));
                String key=identifier();
                expect(":");
                items.add(new Syntax(quotedKey(key)+":"));
                items.add(expression());
            }while(take(","));
            expect("}");
            items.add(new Syntax("}"));
            return parts(items);
        }
        if(keyword("CASE")){
            var items=new ArrayList<Expr>();
            items.add(new Syntax("CASE"));
            if(!peek().text.equalsIgnoreCase("WHEN"))items.add(expression());
            do{
                require("WHEN");
                items.add(new Syntax("WHEN"));
                items.add(expression());
                require("THEN");
                items.add(new Syntax("THEN"));
                items.add(expression());
            }while(peek().text.equalsIgnoreCase("WHEN"));
            if(keyword("ELSE")){items.add(new Syntax("ELSE"));items.add(expression());}
            require("END");
            items.add(new Syntax("END"));
            return parts(items);
        }
        if(keyword("NULL"))return new Literal(null);
        if(keyword("TRUE"))return new Literal(true);
        if(keyword("FALSE"))return new Literal(false);
        if(peek().kind.equals("number"))return new Literal(number());
        if(is("RELATED")&&tokens.get(at+1).text.equals("(")){
            next();expect("(");
            Expr a=endpoint();expect(",");Expr b=endpoint();expect(",");
            if(!peek().kind.equals("string"))throw invalid("Expected relationship label");
            String label=next().text;
            int max=take(",")?hop():1;
            if(max<1)throw invalid("Path bounds must be positive and ordered");
            expect(")");
            return new Related(a,b,label,max);
        }
        boolean obj=is("OBJ")&&tokens.get(at+1).text.equals("(");
        if(!obj&&peek().kind.equals("id")){
            int end=at;
            while(tokens.get(end+1).text.equals(".")&&tokens.get(end+2).kind.equals("id"))end+=2;
            if(tokens.get(end+1).text.equals("("))return function(end);
        }
        if(peek().kind.equals("string")||peek().kind.equals("name")&&!tokens.get(at+1).text.equals("."))
            return new Literal(next().text);
        if(locals.containsKey(peek().text)){return locals.get(next().text);}
        Selector source=obj||is("*")?selector():new Selector(identifier());
        if(take("."))return new Ref(source,identifier(),false);
        if((is("<-")||is("-"))&&arrowAhead())return arrow(source);
        return new Ref(source,null,false);
    }
    private boolean arrowAhead(){
        int i=at+1;
        if(Set.of("id","name","backtick").contains(tokens.get(i).kind))i++;
        return Set.of("*","-","->").contains(tokens.get(i).text);
    }
    private Expr endpoint(){
        if(is("OBJ")&&tokens.get(at+1).text.equals("(")){
            var ids=selector().ids();
            return ids instanceof Parameter p?p:new Literal(ids);
        }
        return expression();
    }
    private Expr function(int end){
        String name=next().text.toLowerCase(Locale.ROOT);
        while(at<=end){expect(".");name+="."+next().text.toLowerCase(Locale.ROOT);}
        expect("(");
        if(Set.of("any","all","none","single","reduce","allreduce").contains(name))return collection(name);
        String[] segments=name.split("\\.");
        if(!FUNCTIONS.contains(name)&&!(TEMPORAL.contains(segments[0])&&(segments.length==1||
            segments.length==2&&Set.of("transaction","statement","realtime","truncate").contains(segments[1]))))
            throw invalid("Expected a native scalar function");
        var items=new ArrayList<Expr>();
        items.add(new Syntax(name+"("));
        if(!is(")"))do{
            if(items.size()>1)items.add(new Syntax(","));
            String form=name.equals("normalize")&&items.size()>1?normalForm():"";
            items.add(form.isEmpty()?expression():new Syntax(form));
        }while(take(","));
        expect(")");
        items.add(new Syntax(")"));
        return parts(items);
    }
    private Expr collection(String name){
        boolean list=name.equals("]"),reduce=name.endsWith("reduce");
        var items=new ArrayList<Expr>();
        items.add(new Syntax(list?"[":name+"("));
        if(list&&!(Set.of("id","backtick").contains(peek().kind)&&tokens.get(at+1).text.equalsIgnoreCase("IN"))){
            if(!is("]"))do{
                if(items.size()>1)items.add(new Syntax(","));
                items.add(expression());
            }while(take(","));
        }else{
            String acc=null;
            Syntax accumulator=null;
            if(reduce){
                acc=identifier();expect("=");
                accumulator=new Syntax("v"+localCount++);
                items.add(accumulator);items.add(new Syntax("="));items.add(expression());
                expect(",");items.add(new Syntax(","));
            }
            String variable=identifier();
            Syntax local=new Syntax("v"+localCount++);
            require("IN");
            items.add(local);items.add(new Syntax("IN"));items.add(expression());
            var old=locals.put(variable,local);
            var prior=reduce?locals.put(acc,accumulator):null;
            if(reduce){
                expect("|");items.add(new Syntax("|"));items.add(expression());
            }
            if(keyword("WHERE")){items.add(new Syntax("WHERE"));items.add(expression());}
            if(list&&take("|")){items.add(new Syntax("|"));items.add(expression());}
            if(reduce)restore(acc,prior);
            restore(variable,old);
        }
        String close=list?"]":")";
        expect(close);items.add(new Syntax(close));
        return parts(items);
    }
    private void restore(String name,Syntax previous){
        if(previous==null)locals.remove(name);else locals.put(name,previous);
    }
    private String identifier(){
        Token token=next();
        if(!Set.of("id","backtick","name").contains(token.kind))throw invalid("Expected identifier at "+token.offset);
        return token.text;
    }
    private Relation arrow(Selector source){
        boolean incoming=take("<-");
        if(!incoming)expect("-");
        String label=null;
        if(Set.of("id","name","backtick").contains(peek().kind))label=identifier();
        int min=1,max=1;
        if(take("*")){min=hop();expect("..");max=hop();if(min<1||max<min)throw invalid("Path bounds must be positive and ordered");}
        boolean outgoing=take("->");if(!outgoing)expect("-");
        if(incoming&&outgoing)throw invalid("Invalid relationship direction");
        Selector target=peek().kind.equals("backtick")?new Selector(identifier()):selector();
        return new Relation(source,target,label,min,max,incoming?-1:outgoing?1:0);
    }
    private int hop(){Token t=next();if(!t.kind.equals("number")||!t.text.matches("[0-9]+"))throw invalid("Expected integer hop bound");try{return Integer.parseInt(t.text);}catch(NumberFormatException e){throw invalid("Hop bound too large");}}
    private Number number(){String sign=take("-")?"-":take("+")?"+":"";Token t=next();if(!t.kind.equals("number"))throw invalid("Expected value");try{String s=sign+t.text;if(s.matches("[+-]?[0-9]+"))return Long.valueOf(s);double v=Double.parseDouble(s);if(!Double.isFinite(v))throw invalid("Nonfinite number");return v;}catch(NumberFormatException e){throw invalid("Number out of range");}}
    private Selector selector() {
        if(take("*"))return new Selector(null);
        if(!is("OBJ")||!tokens.get(at+1).text.equals("("))return new Selector(name());
        next();
        expect("(");
        Object ids;
        if(take("$"))ids=new Parameter(identifier());
        else {
            var literals=new ArrayList<String>();
            do {
                if(!peek().kind.equals("string"))throw invalid("Expected UUID string");
                literals.add(next().text);
            } while(take(","));
            ids=List.copyOf(literals);
        }
        expect(")");
        return new Selector(null,ids);
    }
    private Ref ref() {
        Selector selector=selector();
        boolean dotted=take("."),all=dotted&&take("*");
        return new Ref(selector,dotted&&!all?name():null,all);
    }
    private String name(){Token t=next();if(!Set.of("name","id").contains(t.kind)||t.kind.equals("id")&&Set.of("SELECT","WHERE","ORDER","BY","AS","AND","OR","NOT","IS","NULL","TRUE","FALSE","IN","ASC","DESC","DISTINCT").contains(t.text))throw invalid("Expected identifier at "+t.offset);return t.text;}
    private String alias(){return name();}
    private Token peek(){return tokens.get(at);}private Token next(){Token t=peek();if(at<tokens.size()-1)at++;return t;}
    private boolean is(String text){Token t=peek();return !Set.of("name","string","backtick").contains(t.kind)&&t.text.equals(text);}private boolean take(String text){if(!is(text))return false;at++;return true;}private void expect(String text){if(!take(text))throw invalid("Expected "+text+" at "+peek().offset);}
    private static RuntimeException limit(){return ExceptionHandler.fail("LIMIT_EXCEEDED","Query syntax complexity exceeded");}
    public static RuntimeException invalid(String text){return ExceptionHandler.fail("VALIDATION_FAILED",text);}
}
