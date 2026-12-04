package enderlink.mod;

/** NeoForge 1.20.2+ (META-INF/neoforge.mods.toml, or mods.toml before 1.20.5). */
@net.neoforged.fml.common.Mod(Version.MOD_ID)
public final class NeoForgeEntry {
    public NeoForgeEntry() {
        SelfAttach.run("NeoForge");
    }
}
