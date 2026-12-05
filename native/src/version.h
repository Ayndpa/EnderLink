// The EnderLink for Sunrise version. Players can only play together on the same version.
#pragma once

// Players can only play together on the same EnderLink version: the tunnel protocol and features change between
// releases. Bump this with every release (it is shown in the panel and must match the GitHub release tag).
// The mod (mod/src/lib.rs, VERSION) checks that the bridge it starts reports the same version.
inline const char *kVersion = "0.1.1";
