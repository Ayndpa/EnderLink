package enderlink.mod;

/**
 * Forge, both generations share this annotation type:
 * 1.13+ (META-INF/mods.toml) reads {@code value}; 1.8 - 1.12.2 reads {@code modid} and the rest.
 * Not needed on servers and other players need not have it, hence clientSideOnly / acceptableRemoteVersions.
 */
@net.minecraftforge.fml.common.Mod(value = Version.MOD_ID, modid = Version.MOD_ID, name = "EnderLink",
        version = Version.VERSION, acceptableRemoteVersions = "*", clientSideOnly = true)
public final class ForgeEntry {
    public ForgeEntry() {
        SelfAttach.run("Forge");
    }
}
