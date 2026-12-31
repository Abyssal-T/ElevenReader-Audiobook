package app.morphe.extension.shared;

/**
 * Keeps Morphe's shared runtime classes reachable to R8.
 *
 * The shared extension hooks Utils.setContext() from patched app bytecode,
 * which R8 cannot see while minifying this extension. This kept bridge method
 * gives the runtime library an explicit bytecode reference.
 */
public final class RuntimeAnchor {
    private RuntimeAnchor() {}

    public static void keepRuntimeClasses() {
        Utils.getContext();
    }

    /**
     * R8 cannot see the call injected into the target app's MainActivity. Keep a direct
     * reference to setContext and its transitive logger/startup dependencies in this DEX.
     */
    public static void keepSetContextReachable(android.content.Context context) {
        Utils.setContext(context);
    }
}
