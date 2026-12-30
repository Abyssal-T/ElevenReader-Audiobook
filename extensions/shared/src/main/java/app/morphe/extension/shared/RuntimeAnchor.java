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
}
