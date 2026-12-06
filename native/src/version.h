// The EnderLink for Sunrise version. Players can only play together on the same version.
#pragma once

// Players can only play together on the same EnderLink version: the tunnel protocol and features change between
// releases. Bump this with every release (it is shown in the panel and must match the GitHub release tag).
// The mod (mod/src/lib.rs, VERSION) checks that the bridge it starts reports the same version.
inline const char *kVersion = "0.2.1";

// Wire protocol between bridges: lobby attributes and tunnel packets. Two bridges with the same protocol can play
// together whatever their EnderLink version or game: Minecraft Java edition (main branch), Sunrise (sunrise branch)
// and Horizon (horizon branch); the game still checks its own protocol version when the player joins. Bump it on all
// three branches at once with every incompatible change to the lobby attributes or the tunnel packets.
inline const char *kProtocol = "1";
// Older bridges (Java <= 0.4.3, Sunrise / Horizon <= 0.1.1) send no protocol: with them only the same EnderLink
// version works.
inline bool Compatible(const std::string &version, const std::string &protocol) {
    return protocol.empty() ? version == kVersion : protocol == kProtocol;
}
