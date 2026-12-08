package deposit.service;

import deposit.common.Json;
import java.util.*;

/** Tabular error diagnostics; validation and raw-value policy stay with callers. */
final class TabularDiagnostics {
    private final List<Map<String,Object>> items=new ArrayList<>();

    void add(String code,String rowId,String column,String message){
        items.add(Json.map("severity","error","code",code,"rowId",rowId,"column",column,"message",message));
    }
    List<Map<String,Object>> items(){return items;}
}
