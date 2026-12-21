package com.bencodez.gravestonesplus.storage;

import java.util.UUID;

/** Protection only. Contains neither rewards nor a reference to the stored inventory. */
public record WithheldMarker(UUID owner, long time, UUID world, int x, int y, int z, String displayType) {
    public String identity() {
        return owner + "/" + time + "/" + world + "/" + x + "/" + y + "/" + z;
    }
}
