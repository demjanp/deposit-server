package deposit.common;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.WString;
import com.sun.jna.win32.StdCallLibrary;
import org.neo4j.kernel.extension.*;
import org.neo4j.kernel.extension.context.ExtensionContext;
import org.neo4j.kernel.lifecycle.*;

/** Fail the whole DBMS before database startup. A failed user database alone
 * would still leave Neo4j listening with an available system database. */
public final class MachineSingleton extends ExtensionFactory<MachineSingleton.Dependencies> {
    public interface Dependencies {}
    public MachineSingleton(){super(ExtensionType.GLOBAL,"deposit-machine-singleton");}
    interface Kernel extends StdCallLibrary {
        Pointer CreateMutexW(Pointer security,boolean owner,WString name);
        boolean CloseHandle(Pointer handle);
    }
    @Override public Lifecycle newInstance(ExtensionContext context,Dependencies dependencies) {
        return new LifecycleAdapter() {
            private final Kernel kernel=Native.load("kernel32",Kernel.class);
            private Pointer handle;
            @Override public void init() {
                // Existence, not thread ownership. Windows closes the handle on process exit.
                Pointer candidate=kernel.CreateMutexW(null,false,new WString("Global\\DepositServer"));
                int error=Native.getLastError();
                if(candidate==null||error==183) {
                    if(candidate!=null)kernel.CloseHandle(candidate);
                    throw new IllegalStateException("Deposit Server already active or machine lock inaccessible (Win32 "+error+")");
                }
                handle=candidate;
            }
            @Override public void shutdown() {
                if(handle!=null) {
                    if(!kernel.CloseHandle(handle))throw new IllegalStateException("Cannot release Deposit machine lock");
                    handle=null;
                }
            }
        };
    }
}
