package cn.star.lumen.light.storage;

public interface LumenSkySectionQuery {
    boolean lumen$isAboveUpdatingSkyData(long sectionPos);

    int lumen$getUpdatingSkyTopSectionY(long columnNode);
}
