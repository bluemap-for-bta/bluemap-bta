package bluemapbta.exporter.export;

import net.minecraft.core.block.Block;
import net.minecraft.core.block.Blocks;
import net.minecraft.core.block.entity.TileEntity;
import net.minecraft.core.block.material.Material;
import net.minecraft.core.block.material.Materials;
import net.minecraft.core.enums.LightLayer;
import net.minecraft.core.world.Dimension;
import net.minecraft.core.world.WorldSource;
import net.minecraft.core.world.biome.Biome;
import net.minecraft.core.world.biome.Biomes;
import net.minecraft.core.world.pos.TilePos;
import net.minecraft.core.world.pos.TilePosc;
import net.minecraft.core.world.season.Season;
import net.minecraft.core.world.season.SeasonManager;
import net.minecraft.core.world.season.Seasons;
import net.minecraft.core.world.type.WorldType;
import net.minecraft.core.world.type.WorldTypes;
import net.minecraft.core.world.weather.WeatherManager;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * A tiny world for rendering single blocks: everything not set explicitly is air ({@link Blocks#AIR}; renderers
 * expect a block object, never null), fully lit, in summer plains.
 */
public final class FakeWorld implements WorldSource {

	private record Entry(Block<?> block, int meta) {}

	private final Map<Long, Entry> blocks = new HashMap<>();
	/** Tile entities made on demand for blocks that have one (as a real world has), by position. */
	private final Map<Long, TileEntity> tileEntities = new HashMap<>();

	/** Climate of the fake world (also used to sample colormaps). */
	public static final double TEMPERATURE = 0.5, HUMIDITY = 0.5;

	private static final SeasonManager SEASONS = new SeasonManager(null) {
		@Override public List<Season> getSeasons() { return List.of(Seasons.OVERWORLD_SUMMER); }
		@Override public Season getPreviousSeason() { return Seasons.OVERWORLD_SUMMER; }
		@Override public Season getCurrentSeason() { return Seasons.OVERWORLD_SUMMER; }
		@Override public Season getNextSeason() { return Seasons.OVERWORLD_SUMMER; }
		@Override public float getSeasonProgress() { return 0.5f; }
		@Override public int getDayInSeason() { return 0; }
	};

	/** How often a tile entity was asked for (to find block models that read their tile entity). */
	public int tileEntityReads;

	/** Called with every position whose block is read (null: no listener). */
	public Consumer<TilePosc> readListener;

	private static long key(int x, int y, int z) {
		return ((long) x & 0x3FFFFFF) << 38 | ((long) z & 0x3FFFFFF) << 12 | ((long) y & 0xFFF);
	}

	public void clear() {
		blocks.clear();
		tileEntities.clear();
	}

	public void set(int x, int y, int z, Block<?> block, int meta) {
		long key = key(x, y, z);
		blocks.put(key, new Entry(block, meta));
		tileEntities.remove(key);
	}

	/** Puts a tile entity at a block's position (e.g. with saved data); {@link #set} there removes it. */
	public void setTileEntity(int x, int y, int z, TileEntity tileEntity) {
		tileEntities.put(key(x, y, z), tileEntity);
	}

	private Entry get(TilePosc pos) {
		if (readListener != null) readListener.accept(pos);
		return blocks.get(key(pos.x(), pos.y(), pos.z()));
	}

	@Override public int getHeightBlocks() { return 256; }

	@Override
	public Block<?> getBlockType(TilePosc pos) {
		Entry e = get(pos);
		return e == null ? Blocks.AIR : e.block;
	}

	/**
	 * A fresh tile entity (nothing saved) for a block that has one, as a world has wherever such a block is: some
	 * mods' block models read it (e.g. Signal Industries' multi conduit).
	 */
	@Override
	public TileEntity getTileEntity(TilePosc pos) {
		tileEntityReads++;
		Entry e = get(pos);
		if (e == null || e.block.entitySupplier == null) return null;
		return tileEntities.computeIfAbsent(key(pos.x(), pos.y(), pos.z()), k -> {
			try {
				return TileEntityCapture.newTileEntity(e.block, e.meta, new TilePos(pos.x(), pos.y(), pos.z()), null);
			} catch (Throwable t) {
				return null;
			}
		});
	}
	@Override public float getBrightness(TilePosc pos, int i) { return 1f; }
	@Override public byte getLightIndex(TilePosc pos, int i) { return 15; }
	@Override public float getLightBrightness(TilePosc pos) { return 1f; }

	@Override
	public int getBlockData(TilePosc pos) {
		Entry e = get(pos);
		return e == null ? 0 : e.meta;
	}

	@Override
	public Material getBlockMaterial(TilePosc pos) {
		Entry e = get(pos);
		return e == null ? Materials.AIR : e.block.getMaterial();
	}

	@Override
	public boolean isBlockOpaqueCube(TilePosc pos) {
		Entry e = get(pos);
		return e != null && e.block.isSolidRender();
	}

	@Override
	public boolean isBlockNormalCube(TilePosc pos) {
		Entry e = get(pos);
		return e != null && e.block.isSolidRender();
	}

	@Override public double getBlockTemperature(TilePosc pos) { return TEMPERATURE; }
	@Override public double getBlockHumidity(TilePosc pos) { return HUMIDITY; }
	@Override public double getBlockVariety(TilePosc pos) { return 0.5; }
	@Override public SeasonManager getSeasonManager() { return SEASONS; }
	@Override public WeatherManager getWeatherManager() { return null; }
	@Override public Biome getBlockBiome(TilePosc pos) { return Biomes.OVERWORLD_PLAINS; }
	@Override public int getSavedLightValue(LightLayer layer, TilePosc pos) { return 15; }
	@Override public byte getSavedLightIndex(TilePosc pos) { return (byte) 0xFF; }
	@Override public Dimension getDimension() { return Dimension.OVERWORLD; }
	@Override public WorldType getWorldType() { return WorldTypes.OVERWORLD_DEFAULT; }

	static TilePos pos(int x, int y, int z) {
		return new TilePos(x, y, z);
	}

}
