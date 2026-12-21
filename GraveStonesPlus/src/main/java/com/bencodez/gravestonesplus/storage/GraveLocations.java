package com.bencodez.gravestonesplus.storage;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

import com.bencodez.advancedcore.AdvancedCorePlugin;
import com.bencodez.gravestonesplus.GraveStonesPlus;
import com.bencodez.gravestonesplus.graves.Grave;
import com.bencodez.simpleapi.file.YMLFile;

public class GraveLocations extends YMLFile {
    private static File storeFile(AdvancedCorePlugin plugin) {
        if (plugin instanceof GraveStonesPlus owner && owner.getFeatureIO() != null)
            return owner.getFeatureIO().storeRoot(plugin.getDataFolder().toPath()).resolve("Graves.yml").toFile();
        return new File(plugin.getDataFolder(), "Graves.yml");
    }
	public GraveLocations(AdvancedCorePlugin plugin) {
		super(plugin, storeFile(plugin), true);
	}

    private GraveLocations(AdvancedCorePlugin plugin, org.bukkit.configuration.file.FileConfiguration prepared) {
        super(plugin, storeFile(plugin), plugin.getBukkitScheduler(), false);
        setData(prepared);
    }
    public static GraveLocations prepare(AdvancedCorePlugin plugin, org.bukkit.configuration.file.FileConfiguration data) {
        return new GraveLocations(plugin, data);
    }

	@Override
	public void loadValues() {
	}

	@Override
	public void onFileCreation() {
	}

	public void setGraves(List<Grave> graves) {
		ArrayList<GravesConfig> gravesConfig = new ArrayList<GravesConfig>();
		for (Grave grave : graves) {
			gravesConfig.add(grave.getGravesConfig());
		}
		setGrave(gravesConfig);
	}

	public void setGrave(List<GravesConfig> grave) {
		records("graves");
        setValue("graves", grave);
	}

	public void setBrokenGrave(List<GravesConfig> grave) {
		records("brokengraves");
        setValue("brokengraves", grave);
	}

	/** Update both sections in memory, then perform the single checked atomic publication. */
	public void saveSnapshot(List<GravesConfig> active, List<GravesConfig> broken) {
        records("graves"); records("brokengraves");
		getData().set("brokengraves", broken != null ? broken : new ArrayList<GravesConfig>());
		getData().set("graves", active != null ? active : new ArrayList<GravesConfig>());
        try {
            com.bencodez.gravestonesplus.graves.DurableFeatureState.publishDocument(
                    getdFile().toPath(), getData().saveToString());
        } catch (java.io.IOException failure) {
            throw new java.io.UncheckedIOException("Failed to publish complete grave state", failure);
        }
	}

	public void setBrokenGraves(List<Grave> brokenGraves) {
		ArrayList<GravesConfig> gravesConfig = new ArrayList<GravesConfig>();
		for (Grave grave : brokenGraves) {
			gravesConfig.add(grave.getGravesConfig());
		}
		setBrokenGrave(gravesConfig);
	}

    private List<GravesConfig> records(String key) {
        if (getData() == null) throw new IllegalStateException("Graves.yml unavailable");
        if (!getData().contains(key)) return new ArrayList<>();
        List<?> rows = getData().getList(key);
        if (rows == null) throw new IllegalStateException("Invalid grave section " + key);
        List<GravesConfig> result = new ArrayList<>(rows.size());
        for (Object row : rows) {
            if (!(row instanceof GravesConfig record) || record.hasUnreadableItems())
                throw new IllegalStateException("Unreadable grave in " + key);
            result.add(record);
        }
        return result;
    }

    public List<GravesConfig> loadGraves() { return records("graves"); }
    public List<GravesConfig> loadBrokenGraves() { return records("brokengraves"); }
}
