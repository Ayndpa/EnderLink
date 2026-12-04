package enderlink.mod;

/** Forge 1.7.10 (FML still under cpw.mods). Other players need not have it. */
@cpw.mods.fml.common.Mod(modid = Version.MOD_ID, name = "EnderLink", version = Version.VERSION,
        acceptableRemoteVersions = "*")
public final class LegacyForgeEntry {
    public LegacyForgeEntry() {
        SelfAttach.run("Forge");
    }
}
