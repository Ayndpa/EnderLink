package enderlink.mod;

/** Fabric / Quilt (fabric.mod.json): runs before Minecraft starts, so nearly nothing is loaded yet. */
public final class FabricEntry implements net.fabricmc.loader.api.entrypoint.PreLaunchEntrypoint {
    @Override
    public void onPreLaunch() {
        SelfAttach.run("Fabric");
    }
}
