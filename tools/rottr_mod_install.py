#!/usr/bin/env python3
"""Python port of the TrRebootModTools (arcusmaximus) mod installer, Rise subset.

Faithfully follows, for CdcGame.Rise:
  Shared/Cdc/Archive.cs, Rise/RiseArchive.cs, ArchiveSet.cs,
  Rise/RiseArchiveSet.cs, ArchiveMetaData.cs, ResourceCollection.cs,
  TrResourceCollection.cs, Rise/RiseResourceCollection.cs,
  ResourceUsageCache.cs, ResourceNaming.cs, Rise/RiseResourceNaming.cs,
  CdcHash.cs, Rise/RiseHash.cs, CdcTexture.cs,
  ArchiveDecompressionStream.cs, Serialization/ResourceReader.cs,
  Rise/RiseResourceReader.cs, ModManager/Mod/ModInstaller.cs,
  ModManager/Mod/FolderModPackage.cs, ModManager/Util/ResourceKeyLookup.cs

Deviations forced by the available subset of game archives (documented in
the run report):
  * ArchiveSet contains only bigfile.update3 + endurance (+ previously
    installed mod archives), not the full game folder.
  * ArchiveSet.UpdateResourceDescriptors does not rewrite references to
    archives that are absent from the subset but known to exist in the
    user's full copy (dlcindex values from all .nfo files).  The real
    manager, run against the full game folder, would keep those
    references untouched as well.
  * ResourceUsageCache does not read original file paths of resources
    (only used to identify mod files by original path; our mod files are
    all identified by numeric resource id in the file name).
"""
import hashlib
import os
import re
import struct
import sys
import zlib
from dataclasses import dataclass, field

MAGIC = 0x53464154
CDRM_MAGIC = 0x4D524443
MAX_CHUNK = 0x40000
FULL_LOCALE = 0xFFFFFFFFFFFFFFFF

# ResourceType
RT_UNKNOWN, RT_EMPTY, RT_ANIMATION, RT_SPEEDTREE, RT_BLENDSHAPE, RT_TEXTURE = 0, 1, 2, 3, 4, 5
RT_SOUNDBANK, RT_DTP, RT_SCRIPT, RT_SHADERLIB, RT_MATERIAL = 6, 7, 8, 9, 10
RT_GLOBALCONTENTREF, RT_MODEL, RT_COLLISIONMODEL, RT_OBJECTREF, RT_ANIMATIONLIB = 11, 12, 13, 14, 15
RT_MAX = 18
TYPE_NAMES = {0: "Unknown", 1: "Empty", 2: "Animation", 3: "SpeedTree", 4: "BlendShapeDriver",
              5: "Texture", 6: "SoundBank", 7: "Dtp", 8: "Script", 9: "ShaderLib", 10: "Material",
              11: "GlobalContentReference", 12: "Model", 13: "CollisionModel",
              14: "ObjectReference", 15: "AnimationLib", 16: "Biome", 17: "LocalString"}
SUB_MODEL, SUB_MODELDATA, SUB_TEXTURE = 26, 27, 5

# RiseResourceNaming mappings, in declaration order (first match wins)
MAPPINGS = [
    ((RT_ANIMATION, 0), [".tr10anim", ".anim"]),
    ((15, 0), [".tr10animlib", ".trigger"]),
    ((RT_COLLISIONMODEL, 0), [".tr10cmodel", ".tr2cmesh"]),
    ((RT_DTP, 0), [".tr10dtp", ".dtp"]),
    ((RT_DTP, 9999), [".tr10layer"]),
    ((RT_GLOBALCONTENTREF, 0), [".tr10contentref", ".object"]),
    ((RT_MATERIAL, 0), [".tr10material", ".material"]),
    ((RT_MODEL, 117), [".tr10cubelut"]),
    ((RT_MODEL, SUB_MODEL), [".tr10modeldata", ".tr2mesh"]),
    ((RT_MODEL, SUB_MODELDATA), [".tr10modeldata", ".tr2mesh"]),
    ((RT_MODEL, 116), [".tr10shresource"]),
    ((RT_OBJECTREF, 0), [".tr10objectref", ".grplist"]),
    ((RT_BLENDSHAPE, 0), [".tr10drivers", ".psdres"]),
    ((RT_SCRIPT, 0), [".tr10script", ".script"]),
    ((RT_SHADERLIB, 0), [".tr10shaderlib"]),
    ((RT_SOUNDBANK, 0), [".tr10sound", ".sound"]),
    ((RT_TEXTURE, 0), [".dds", ".tr2pcd"]),
]


def get_type(file_path):
    ext = os.path.splitext(file_path)[1].lower()
    for key, exts in MAPPINGS:
        if ext in exts:
            return key
    return (RT_UNKNOWN, 0)


@dataclass(frozen=True)
class ResourceKey:
    type: int
    subtype: int
    id: int
    locale: int = FULL_LOCALE

    def eq_key(self):
        # C# ResourceKey.Equals ignores SubType
        return (self.type, self.id, self.locale)

    def __hash__(self):
        return hash(self.eq_key())

    def __eq__(self, other):
        return isinstance(other, ResourceKey) and self.eq_key() == other.eq_key()

    def __str__(self):
        s = f"{TYPE_NAMES.get(self.type, self.type)}:{self.id}"
        if self.locale != FULL_LOCALE:
            s += f":{self.locale:016X}"
        return s


def try_get_resource_key(file_path):
    rtype, subtype = get_type(file_path)
    if rtype == 0:
        return None
    m = re.search(r"(?:^|[\\/\.])(\d+)\.\w+$", file_path)
    if not m:
        return None
    return ResourceKey(rtype, subtype, int(m.group(1)), FULL_LOCALE)


_CRC_TABLE = []
for _i in range(256):
    _h = _i << 24
    for _ in range(8):
        _h = ((_h << 1) ^ 0x04C11DB7) & 0xFFFFFFFF if _h & 0x80000000 else (_h << 1) & 0xFFFFFFFF
    _CRC_TABLE.append(_h)


def cdc_hash32(s):
    # Table-driven equivalent of CdcHash.Calculate32 (verified against the
    # bitwise version).
    h = 0xFFFFFFFF
    for b in s.encode("utf-8"):
        h = ((h << 8) ^ _CRC_TABLE[((h >> 24) ^ b) & 0xFF]) & 0xFFFFFFFF
    return (~h) & 0xFFFFFFFF


class HashLookup:
    def __init__(self, list_path):
        self.table = {}
        with open(list_path, encoding="utf-8", errors="replace") as f:
            for line in f:
                line = line.rstrip("\r\n")
                if line:
                    self.table[cdc_hash32(line)] = line

    def lookup(self, h):
        return self.table.get(h)


# ---------------------------------------------------------------- metadata
class ArchiveMetaData:
    def __init__(self, file_path):
        self.file_path = file_path
        self.name = None
        self.game_id = 0
        self.package_id = 0
        self.chunk = 0
        self.version = 0
        self.required = True
        self.bigfile = True
        self.dlc_index = 0
        self.mount = False
        self.unmount = True
        self.features = []
        self.licenses = []
        self.custom_entries = []

    @classmethod
    def create(cls, file_path, game_id, version, package_id, dlc_index):
        md = cls(file_path)
        base = os.path.splitext(os.path.basename(file_path))[0]
        md.name = base.replace("bigfile.", "").replace(".000", "")
        md.game_id = game_id
        md.version = version
        md.package_id = package_id
        md.dlc_index = dlc_index
        md.save()
        return md

    @classmethod
    def load(cls, file_path):
        md = cls(file_path)
        with open(file_path, encoding="utf-8") as f:
            lines = f.read().splitlines()
        parts = lines[0].split(" ")
        md.name = parts[0]
        props = {"bap": "game_id", "package": "package_id", "chunk": "chunk",
                 "version": "version", "dlcindex": "dlc_index"}
        bools = {"required": "required", "bigfile": "bigfile", "mount": "mount", "unmount": "unmount"}
        for i in range(1, len(parts), 2):
            key, value = parts[i], int(parts[i + 1])
            if key in props:
                setattr(md, props[key], value)
            elif key in bools:
                setattr(md, bools[key], bool(value))
            else:
                raise ValueError(f"Unrecognized .nfo property {key}")
        for line in lines[1:]:
            if not line.strip() or " " not in line:
                continue
            key, value = line.split(" ", 1)
            {"feature": md.features, "license": md.licenses,
             "custom": md.custom_entries}[key].append(value)
        return md

    @property
    def enabled(self):
        return os.path.exists(self.file_path.replace(".disabled", ""))

    def save(self):
        props = [("bap", self.game_id), ("package", self.package_id), ("chunk", self.chunk),
                 ("version", self.version), ("required", int(self.required)),
                 ("bigfile", int(self.bigfile)), ("dlcindex", self.dlc_index),
                 ("mount", int(self.mount)), ("unmount", int(self.unmount))]
        with open(self.file_path, "w", encoding="utf-8", newline="\n") as f:
            f.write(self.name + "".join(f" {k} {v}" for k, v in props) + "\n")
            for v in self.features:
                f.write(f"feature {v}\n")
            for v in self.licenses:
                f.write(f"license {v}\n")
            for v in self.custom_entries:
                f.write(f"custom {v}\n")


# ---------------------------------------------------------------- descriptors
@dataclass
class BlobDesc:
    archive_id: int
    archive_sub_id: int
    archive_part: int
    offset: int
    length: int


@dataclass
class FileDesc(BlobDesc):
    name_hash: int = 0
    locale: int = FULL_LOCALE

    @property
    def key(self):
        return (self.name_hash, self.locale)


@dataclass
class ResourceDesc(BlobDesc):
    type: int = 0
    subtype: int = 0
    id: int = 0
    locale: int = FULL_LOCALE
    decompression_offset: int = 0
    ref_definitions_size: object = None
    body_size: int = 0
    enabled: bool = True

    @property
    def key(self):
        return ResourceKey(self.type, self.subtype, self.id, self.locale)


# ---------------------------------------------------------------- collection
class ResourceCollection:
    """RiseResourceCollection: header 32B, identifications 20B each,
    dependencies+includes (locale u32 + zero-terminated string),
    locations 24B each."""

    def __init__(self, name_hash, locale, data):
        self.name_hash = name_hash
        self.locale = locale
        (self.version, self.include_length, self.dependencies_length,
         self.padding_length, self.size, self.flags, num_resources,
         self.main_resource_index) = struct.unpack_from("<8i", data, 0)
        if self.version != 22:
            raise ValueError(f"Only version 22 .drm files are supported (got {self.version})")
        pos = 32
        self.identifications = []
        for _ in range(num_resources):
            body, rtype, flags, padding, subtype_refdef, rid, loc = struct.unpack_from("<IBBhII I".replace(" ", ""), data, pos)
            self.identifications.append({
                "body_size": body, "type": rtype, "flags": flags, "padding": padding,
                "subtype_refdef": subtype_refdef, "id": rid, "locale": loc})
            pos += 20
        self.dependencies, pos = self._read_deps(data, pos, self.dependencies_length)
        self.includes, pos = self._read_deps(data, pos, self.include_length)
        self.locations = []
        for _ in range(num_resources):
            unique, padding, part, arch_id, off, size, decomp = struct.unpack_from("<iihhIII", data, pos)
            self.locations.append({
                "unique_key": unique, "padding": padding, "archive_part": part,
                "archive_id": arch_id, "offset": off, "size": size,
                "decompression_offset": decomp})
            pos += 24
        self._descriptors = None
        self._key_lookup = None

    @staticmethod
    def _read_deps(data, pos, length):
        deps = []
        end = pos + length
        while pos < end:
            locale = struct.unpack_from("<I", data, pos)[0]
            pos += 4
            zero = data.index(b"\x00", pos)
            deps.append((locale, data[pos:zero].decode("utf-8")))
            pos = zero + 1
        return deps, pos

    @staticmethod
    def _subtype(ident):
        return (ident["subtype_refdef"] & 0xFF) >> 1

    @staticmethod
    def _refdef(ident):
        return ident["subtype_refdef"] >> 8

    def _make_desc(self, ident, loc):
        return ResourceDesc(
            archive_id=loc["archive_id"], archive_sub_id=0,
            archive_part=loc["archive_part"], offset=loc["offset"], length=loc["size"],
            type=loc["unique_key"] >> 24, subtype=self._subtype(ident),
            id=loc["unique_key"] & 0x00FFFFFF,
            locale=0xFFFFFFFF00000000 | ident["locale"],
            decompression_offset=loc["decompression_offset"],
            ref_definitions_size=self._refdef(ident), body_size=ident["body_size"],
            enabled=ident["type"] != RT_EMPTY)

    @property
    def resources(self):
        if self._descriptors is None:
            self._descriptors = [self._make_desc(i, l)
                                 for i, l in zip(self.identifications, self.locations)]
        return self._descriptors

    def contains(self, resource_key):
        if self._key_lookup is None:
            self._key_lookup = set()
            for ident, loc in zip(self.identifications, self.locations):
                self._key_lookup.add(ResourceKey(
                    loc["unique_key"] >> 24, self._subtype(ident),
                    loc["unique_key"] & 0x00FFFFFF,
                    0xFFFFFFFF00000000 | ident["locale"]))
        return resource_key in self._key_lookup

    def add_from(self, other, other_idx):
        idx = len(self.identifications)
        self.identifications.append(dict(other.identifications[other_idx]))
        self.locations.append(dict(other.locations[other_idx]))
        self._descriptors = None
        if self._key_lookup is not None:
            self._key_lookup.add(self.resources[idx].key)
        return idx

    def add(self, desc):
        idx = len(self.identifications)
        self.identifications.append({
            "body_size": 0, "type": desc.type & 0xFF, "flags": 0, "padding": 0,
            "subtype_refdef": (desc.subtype << 1) & 0xFF, "id": desc.id,
            "locale": desc.locale & 0xFFFFFFFF})
        self.locations.append({
            "unique_key": ((desc.type << 24) | desc.id) & 0xFFFFFFFF, "padding": 0,
            "archive_part": 0, "archive_id": 0, "offset": 0, "size": 0,
            "decompression_offset": 0})
        if self._descriptors is not None:
            self._descriptors.append(desc)
        if self._key_lookup is not None:
            self._key_lookup.add(desc.key)
        self.set(idx, desc)
        return idx

    def set(self, index, desc):
        ident = self.identifications[index]
        if desc.ref_definitions_size is not None:
            ident["subtype_refdef"] = (ident["subtype_refdef"] & 0xFF) | (desc.ref_definitions_size << 8)
            ident["body_size"] = desc.body_size
        else:
            ident["body_size"] = (desc.body_size - self._refdef(ident)) & 0xFFFFFFFF
        if desc.enabled:
            ident["type"] = desc.type if desc.type < RT_MAX else RT_COLLISIONMODEL
        else:
            ident["type"] = RT_EMPTY
        loc = self.locations[index]
        loc["archive_id"] = desc.archive_id & 0xFF
        loc["archive_part"] = desc.archive_part
        loc["offset"] = desc.offset
        loc["size"] = desc.length
        loc["decompression_offset"] = desc.decompression_offset
        if self._descriptors is not None:
            self._descriptors[index] = desc

    def write(self):
        out = bytearray()
        dep_len = sum(4 + len(p.encode("utf-8")) + 1 for _, p in self.dependencies)
        inc_len = sum(4 + len(p.encode("utf-8")) + 1 for _, p in self.includes)
        out += struct.pack("<8i", self.version, inc_len, dep_len, self.padding_length,
                           self.size, self.flags, len(self.identifications),
                           self.main_resource_index)
        for ident in self.identifications:
            out += struct.pack("<IBBhIII", ident["body_size"], ident["type"], ident["flags"],
                               ident["padding"], ident["subtype_refdef"], ident["id"],
                               ident["locale"])
        for deps in (self.dependencies, self.includes):
            for locale, path in deps:
                out += struct.pack("<I", locale) + path.encode("utf-8") + b"\x00"
        for loc in self.locations:
            out += struct.pack("<iihhIII", loc["unique_key"], loc["padding"],
                               loc["archive_part"], loc["archive_id"], loc["offset"],
                               loc["size"], loc["decompression_offset"])
        return bytes(out)


# ---------------------------------------------------------------- archive
def decompress_blob(data):
    """ArchiveDecompressionStream: CDRM header + chunk table + chunks."""
    magic, _type, num_chunks, _ = struct.unpack_from("<4i", data, 0)
    if magic != CDRM_MAGIC:
        raise ValueError("Invalid CDRM magic")
    chunk_offset = (16 + 8 * num_chunks + 0xF) & ~0xF
    out = bytearray()
    pos = 16
    for _ in range(num_chunks):
        uncomp = struct.unpack_from("<i", data, pos)[0] >> 8
        comp = struct.unpack_from("<i", data, pos + 4)[0]
        pos += 8
        chunk = data[chunk_offset:chunk_offset + comp]
        if comp == uncomp:
            out += chunk
        else:
            out += zlib.decompressobj(-15).decompress(chunk[2:])
        chunk_offset = (chunk_offset + comp + 0xF) & ~0xF
    return bytes(out)


class Archive:
    def __init__(self, base_path, metadata, hash_lookup):
        self.base_path = base_path
        self.metadata = metadata
        self.hash_lookup = hash_lookup
        self.id = 0
        self.sub_id = 0
        self.num_parts = 1
        self.files = []
        self.max_files = 0
        self._streams = None
        self._next_file_desc_pos = 0
        self._has_written_resources = False

    @property
    def mod_name(self):
        if self.metadata:
            for c in self.metadata.custom_entries:
                if c.startswith("mod:"):
                    return c[4:]
        return None

    @classmethod
    def create(cls, base_path, archive_id, sub_id, metadata, max_files, hash_lookup):
        arch = cls(base_path, metadata, hash_lookup)
        arch.id = archive_id
        arch.sub_id = sub_id
        arch.max_files = max_files
        stream = open(base_path, "w+b")
        arch._streams = [stream]
        stream.write(struct.pack("<5i", MAGIC, 4, 1, 0, archive_id))
        platform = b"pcx64-w" + b"\x00" * (0x20 - 7)
        stream.write(platform)
        arch._next_file_desc_pos = stream.tell()
        empty = struct.pack("<IIIIhhI", 0, 0, 0, 0, 0, 0, 0)
        for _ in range(max_files):
            stream.write(empty)
        stream.flush()
        return arch

    @classmethod
    def open(cls, base_path, metadata, hash_lookup):
        arch = cls(base_path, metadata, hash_lookup)
        with open(base_path, "rb") as f:
            magic, version, num_parts, num_files, archive_id = struct.unpack("<5i", f.read(20))
            if magic != MAGIC:
                raise ValueError(f"Invalid magic in {base_path}")
            if version != 4:
                raise ValueError(f"Only version 4 archives supported ({base_path}: {version})")
            arch.num_parts = num_parts
            arch.max_files = num_files
            arch.id = archive_id
            f.seek(0x34)
            for _ in range(num_files):
                name_hash, locale, uncomp, _comp, part, arch_id, offset = struct.unpack(
                    "<IIIIhhI", f.read(24))
                arch.files.append(FileDesc(
                    archive_id=arch_id,
                    archive_sub_id=arch.sub_id if arch_id == arch.id else 0,
                    archive_part=part, offset=offset, length=uncomp,
                    name_hash=name_hash, locale=0xFFFFFFFF00000000 | locale))
        return arch

    def part_path(self, part):
        return self.base_path.replace(".000.tiger", f".{part:03d}.tiger")

    @property
    def streams(self):
        if self._streams is None:
            self._streams = []
            mode = "r+b" if self.mod_name is not None else "rb"
            for i in range(self.num_parts):
                self._streams.append(open(self.part_path(i), mode))
        return self._streams

    def close_streams(self):
        if self._streams:
            for s in self._streams:
                s.close()
            self._streams = None

    def read_blob_raw(self, blob):
        stream = self.streams[blob.archive_part]
        stream.seek(blob.offset)
        return stream.read(blob.length)

    def open_file_bytes(self, file_desc):
        raw = self.read_blob_raw(file_desc)
        if len(raw) >= 4 and struct.unpack_from("<i", raw, 0)[0] == CDRM_MAGIC:
            return decompress_blob(raw)
        return raw

    def open_resource_bytes(self, resource):
        raw = self.read_blob_raw(resource)
        if (resource.ref_definitions_size or 0) + resource.body_size == resource.length:
            return raw
        return decompress_blob(raw)

    def get_resource_collection(self, file_desc):
        path = self.hash_lookup.lookup(file_desc.name_hash)
        if path is None or not path.endswith(".drm"):
            return None
        try:
            return ResourceCollection(file_desc.name_hash, file_desc.locale,
                                      self.open_file_bytes(file_desc))
        except Exception:
            return None

    def add_file(self, name_hash, locale, data):
        if len(self.files) == self.max_files:
            raise RuntimeError("Can't add any further files")
        stream = self.streams[-1]
        stream.seek(0, os.SEEK_END)
        while stream.tell() % 0x10:
            stream.write(b"\x00")
        offset = stream.tell()
        stream.write(data)
        file_desc = FileDesc(archive_id=self.id, archive_sub_id=self.sub_id, archive_part=0,
                             offset=offset, length=len(data), name_hash=name_hash, locale=locale)
        index = self.streams[0]
        index.seek(self._next_file_desc_pos)
        index.write(struct.pack("<IIIIhhI", name_hash & 0xFFFFFFFF, locale & 0xFFFFFFFF,
                                len(data), 0, 0, self.id, offset))
        self._next_file_desc_pos = index.tell()
        self.files.append(file_desc)
        index.seek(0xC)
        index.write(struct.pack("<i", len(self.files)))
        index.flush()
        return file_desc

    def add_resource(self, data):
        stream = self.streams[-1]
        stream.seek(0, os.SEEK_END)
        resource_offset = (stream.tell() + 0xF) & ~0xF
        if self._has_written_resources:
            next_marker_offset = stream.tell() - 0x10
            stream.seek(stream.tell() - 0xC)
            stream.write(struct.pack("<i", resource_offset - next_marker_offset))
            stream.seek(stream.tell() + 8)
        while stream.tell() % 0x10:
            stream.write(b"\x00")
        assert stream.tell() == resource_offset
        self._write_resource(stream, data)
        resource_length = stream.tell() - resource_offset
        while stream.tell() % 0x10:
            stream.write(b"\x00")
        stream.write(struct.pack("<i", 0x5458454E))  # "NEXT"
        stream.write(struct.pack("<i", 0))
        while stream.tell() % 0x10:
            stream.write(b"\x00")
        stream.flush()
        self._has_written_resources = True
        return BlobDesc(self.id, self.sub_id, len(self.streams) - 1,
                        resource_offset, resource_length)

    @staticmethod
    def _write_resource(stream, data):
        num_chunks = (len(data) + MAX_CHUNK - 1) // MAX_CHUNK
        stream.write(struct.pack("<4i", CDRM_MAGIC, 0, num_chunks, 0))
        chunk_sizes_offset = stream.tell()
        stream.write(b"\x00" * (8 * num_chunks))
        while stream.tell() % 0x10:
            stream.write(b"\x00")
        remaining = len(data)
        pos = 0
        for _ in range(num_chunks):
            chunk = data[pos:pos + MAX_CHUNK]
            pos += len(chunk)
            chunk_pos = stream.tell()
            compressor = zlib.compressobj(6, zlib.DEFLATED, -15)
            compressed = compressor.compress(chunk) + compressor.flush()
            stream.write(b"\x78\x9c" + compressed + struct.pack("<i", 0))
            compressed_size = stream.tell() - chunk_pos
            compression_type = 0x02
            if compressed_size > MAX_CHUNK:
                stream.seek(chunk_pos)
                stream.write(chunk)
                stream.truncate()
                compressed_size = len(chunk)
                compression_type = 0x01
            stream.seek(chunk_sizes_offset)
            stream.write(struct.pack("<i", (len(chunk) << 8) | compression_type))
            stream.write(struct.pack("<i", compressed_size))
            chunk_sizes_offset += 8
            stream.seek(0, os.SEEK_END)
            while stream.tell() % 0x10:
                stream.write(b"\x00")
            remaining -= len(chunk)


# ---------------------------------------------------------------- archive set
class ArchiveSet:
    def __init__(self, archives, output_folder, hash_lookup, known_archive_ids):
        self.archives = {}          # (id, sub_id) -> Archive
        self.duplicate_archives = []
        self.files = {}             # (name_hash, locale) -> FileDesc
        self.output_folder = output_folder
        self.hash_lookup = hash_lookup
        self.known_archive_ids = known_archive_ids
        self._collection_cache = {}
        self._resource_bytes_cache = {}
        for arch in archives:
            key = (arch.id, arch.sub_id)
            if key not in self.archives:
                self.archives[key] = arch
            else:
                self.duplicate_archives.append(arch)
        for arch in self.sorted_archives():
            for f in arch.files:
                self.files[f.key] = f

    def sorted_archives(self):
        result = [a for a in self.archives.values()
                  if a.metadata is not None and a.metadata.enabled]
        result.sort(key=lambda a: (a.metadata.version, not a.metadata.required,
                                   a.metadata.package_id, a.metadata.chunk, a.sub_id))
        return result

    def get_archive(self, archive_id, sub_id):
        return self.archives.get((archive_id, sub_id))

    def get_file(self, name_hash, locale=FULL_LOCALE):
        return self.files.get((name_hash, locale))

    def get_resource_collection(self, file_desc):
        # Cache the decompressed .drm bytes, but parse a fresh collection
        # object each time (callers mutate collections during install).
        cache_key = (file_desc.archive_id, file_desc.archive_sub_id,
                     file_desc.name_hash, file_desc.locale, file_desc.offset)
        if cache_key not in self._collection_cache:
            archive = self.archives[(file_desc.archive_id, file_desc.archive_sub_id)]
            path = self.hash_lookup.lookup(file_desc.name_hash)
            if path is None or not path.endswith(".drm"):
                self._collection_cache[cache_key] = None
            else:
                try:
                    self._collection_cache[cache_key] = archive.open_file_bytes(file_desc)
                except Exception:
                    self._collection_cache[cache_key] = None
        data = self._collection_cache[cache_key]
        if data is None:
            return None
        try:
            return ResourceCollection(file_desc.name_hash, file_desc.locale, data)
        except Exception:
            return None

    def open_resource_bytes(self, resource):
        cache_key = (resource.archive_id, resource.archive_sub_id,
                     resource.archive_part, resource.offset, resource.length)
        if cache_key not in self._resource_bytes_cache:
            self._resource_bytes_cache[cache_key] = \
                self.archives[(resource.archive_id, resource.archive_sub_id)] \
                .open_resource_bytes(resource)
        return self._resource_bytes_cache[cache_key]

    def create_mod_archive(self, mod_name, max_files, version, archive_id):
        simplified = re.sub(r"[^-.\w]", "_", mod_name).lower()
        simplified = re.sub(r"__+", "_", simplified).strip("_")
        game_id = next((a.metadata.game_id for a in self.archives.values()
                        if a.metadata and a.metadata.game_id > 0), 0)
        steam_id = None
        for a in self.archives.values():
            if a.metadata:
                for c in a.metadata.custom_entries:
                    if c.startswith("steamID:"):
                        steam_id = c
                        break
            if steam_id:
                break
        # Task instruction: steamID from update3
        steam_id = "steamID:391220"
        nfo_path = os.path.join(self.output_folder,
                                f"bigfile._mod.{simplified}.000.000.nfo")
        metadata = ArchiveMetaData.create(nfo_path, game_id, version, archive_id, archive_id)
        if steam_id:
            metadata.custom_entries.append(steam_id)
        metadata.custom_entries.append("mod:" + mod_name)
        metadata.save()
        tiger_path = os.path.join(self.output_folder,
                                  f"bigfile._mod.{simplified}.000.000.tiger")
        return Archive.create(tiger_path, archive_id, 0, metadata, max_files,
                              self.hash_lookup)

    def add(self, archive, game_usage_cache, report):
        self.archives[(archive.id, archive.sub_id)] = archive
        self._update_resource_descriptors(game_usage_cache, report)

    def _update_resource_descriptors(self, game_usage_cache, report):
        sorted_archives = self.sorted_archives()
        first_mod_idx = next((i for i, a in enumerate(sorted_archives)
                              if a.mod_name is not None), len(sorted_archives))
        self.files.clear()
        for arch in sorted_archives[:first_mod_idx]:
            for f in arch.files:
                self.files[f.key] = f
        usage_cache = ResourceUsageCache(game_usage_cache)
        archive_ids = {a.id for a in sorted_archives}
        mod_resources = {}
        for arch in sorted_archives[first_mod_idx:]:
            for file_desc in arch.files:
                collection = arch.get_resource_collection(file_desc)
                if collection is None:
                    self.files[file_desc.key] = file_desc
                    continue
                changes = False
                for idx in range(len(collection.resources)):
                    resource = collection.resources[idx]
                    if resource.archive_id == arch.id and resource.archive_sub_id == arch.sub_id:
                        usage_cache.add_resource(self, collection, idx)
                        mod_resources[resource.key] = resource
                    elif resource.key in mod_resources and (
                            resource.archive_id != mod_resources[resource.key].archive_id or
                            resource.archive_sub_id != mod_resources[resource.key].archive_sub_id):
                        collection.set(idx, mod_resources[resource.key])
                        changes = True
                        report["descriptor_rewrites_to_mod"] += 1
                    elif resource.archive_id not in archive_ids and \
                            resource.archive_id not in self.known_archive_ids:
                        game_resource = usage_cache.get_resource_descriptor(self, resource.key)
                        if game_resource is None:
                            game_resource = ResourceDesc(
                                archive_id=sorted_archives[0].id,
                                archive_sub_id=sorted_archives[0].sub_id,
                                archive_part=0, offset=0, length=0,
                                type=resource.type, subtype=resource.subtype,
                                id=resource.id, locale=resource.locale,
                                decompression_offset=0, ref_definitions_size=0,
                                body_size=0, enabled=False)
                        collection.set(idx, game_resource)
                        changes = True
                        report["descriptor_rewrites_missing_archive"] += 1
                if changes:
                    data = collection.write()
                    stream = arch.streams[file_desc.archive_part]
                    stream.seek(file_desc.offset)
                    stream.write(data)
                    stream.flush()
                    report["collections_rewritten_in_place"] += 1
                self.files[file_desc.key] = file_desc

    def close_streams(self):
        for arch in list(self.archives.values()) + self.duplicate_archives:
            arch.close_streams()


# ---------------------------------------------------------------- usage cache
class ResourceUsageCache:
    def __init__(self, base_cache=None):
        self.base_cache = base_cache
        self.usages = {}       # ResourceKey -> {(hash, locale): idx}
        self.locales = {}      # (type, id) -> [locale]
        self._usage_locales_by_hash = {}  # ResourceKey -> {hash: {locale}}

    def add_archive_set(self, archive_set):
        collection_files = [f for f in archive_set.files.values()
                            if (archive_set.hash_lookup.lookup(f.name_hash) or "")
                            .endswith(".drm")]
        for file_desc in collection_files:
            collection = archive_set.get_resource_collection(file_desc)
            if collection is not None:
                self.add_resource_collection(archive_set, collection)
        return len(collection_files)

    def add_archive(self, archive, archive_set):
        for file_desc in archive.files:
            if (archive_set.hash_lookup.lookup(file_desc.name_hash) or "").endswith(".drm"):
                collection = archive_set.get_resource_collection(file_desc)
                if collection is not None:
                    self.add_resource_collection(archive_set, collection)

    def _discard_usage(self, resource_key, collection_key):
        usages = self.usages.get(resource_key)
        if usages is not None and collection_key in usages:
            del usages[collection_key]
            by_hash = self._usage_locales_by_hash.get(resource_key)
            if by_hash is not None:
                locales = by_hash.get(collection_key[0])
                if locales is not None:
                    locales.discard(collection_key[1])
                    if not locales:
                        del by_hash[collection_key[0]]

    def add_resource_collection(self, archive_set, collection):
        # Fast path over identifications/locations directly: the subset has
        # ~5M resource entries, so building ResourceDesc/ResourceKey objects
        # per entry is too slow in Python. Semantics match
        # ResourceUsageCache.AddResourceCollection/AddResource in C#:
        # remove this collection's old usages, suppress locale-specific
        # collections when a full-locale one exists (and vice versa).
        # Usages are keyed by (type, id, locale) tuples (C# equality
        # ignores subtype).
        name_hash = collection.name_hash
        coll_locale = collection.locale
        file_key = (name_hash, coll_locale)
        usages_map = self.usages
        by_hash_map = self._usage_locales_by_hash
        locales_map = self.locales
        for idx, (ident, loc) in enumerate(zip(collection.identifications,
                                               collection.locations)):
            unique = loc["unique_key"]
            rtype = unique >> 24
            rid = unique & 0x00FFFFFF
            res_locale = 0xFFFFFFFF00000000 | ident["locale"]
            key = (rtype, rid, res_locale)
            usages = usages_map.get(key)
            if usages is None:
                usages = usages_map[key] = {}
            elif file_key in usages:
                del usages[file_key]
                by_hash = by_hash_map.get(key)
                if by_hash is not None:
                    locs = by_hash.get(name_hash)
                    if locs is not None:
                        locs.discard(coll_locale)
                        if not locs:
                            del by_hash[name_hash]
            if coll_locale == FULL_LOCALE:
                if file_key not in usages:
                    by_hash = by_hash_map.get(key)
                    if by_hash:
                        for locale in list(by_hash.get(name_hash, ())):
                            old_key = (name_hash, locale)
                            if old_key in usages:
                                del usages[old_key]
                            locs = by_hash.get(name_hash)
                            if locs is not None:
                                locs.discard(locale)
                                if not locs:
                                    del by_hash[name_hash]
            else:
                if (name_hash, FULL_LOCALE) in usages:
                    continue
            usages[file_key] = idx
            by_hash_map.setdefault(key, {}).setdefault(name_hash, set()).add(coll_locale)
            if res_locale != FULL_LOCALE:
                locales = locales_map.setdefault((rtype, rid), [])
                if res_locale not in locales:
                    locales.append(res_locale)

    def add_resource(self, archive_set, collection, idx):
        resource = collection.resources[idx]
        key = resource.key.eq_key()
        usages = self.usages.setdefault(key, {})
        collection_key = (collection.name_hash, collection.locale)
        if collection.locale == FULL_LOCALE:
            if collection_key not in usages:
                by_hash = self._usage_locales_by_hash.get(key, {})
                for locale in list(by_hash.get(collection.name_hash, ())):
                    self._discard_usage(key, (collection.name_hash, locale))
        else:
            if (collection.name_hash, FULL_LOCALE) in usages:
                return
        usages[collection_key] = idx
        self._usage_locales_by_hash.setdefault(key, {}) \
            .setdefault(collection.name_hash, set()).add(collection.locale)
        if resource.locale != FULL_LOCALE:
            locales = self.locales.setdefault((resource.type, resource.id), [])
            if resource.locale not in locales:
                locales.append(resource.locale)

    def get_locales(self, rtype, rid):
        mine = self.locales.get((rtype, rid))
        base = self.base_cache.locales.get((rtype, rid)) if self.base_cache else None
        if mine is not None and base is not None:
            return list(dict.fromkeys(mine + base))
        return mine if mine is not None else base

    def get_usages(self, archive_set, resource_key):
        result = []
        usages = self.usages.get(resource_key.eq_key())
        if self.base_cache is not None:
            for collection_ref, idx in self.base_cache.get_usages(archive_set, resource_key):
                if usages is not None:
                    if (collection_ref.name_hash, collection_ref.locale) in usages:
                        continue
                    if collection_ref.locale != FULL_LOCALE and \
                            (collection_ref.name_hash, FULL_LOCALE) in usages:
                        continue
                result.append((collection_ref, idx))
        if usages:
            for (name_hash, locale), idx in usages.items():
                collection_file = archive_set.get_file(name_hash, locale)
                if collection_file is not None:
                    result.append((collection_file, idx))
        return result

    def get_usages_by_type_id(self, archive_set, rtype, rid):
        locales = self.get_locales(rtype, rid)
        if locales is None:
            return self.get_usages(archive_set, ResourceKey(rtype, 0, rid, FULL_LOCALE))
        result = []
        for locale in locales:
            result += self.get_usages(archive_set, ResourceKey(rtype, 0, rid, locale))
        return result

    def get_resource_descriptor(self, archive_set, resource_key):
        usages = self.get_usages(archive_set, resource_key)
        if not usages:
            return None
        # Subset adaptation: prefer a usage whose resource blob lives in an
        # archive we actually have (in the full game folder every archive
        # is present, so the manager just takes the first usage).
        fallback = None
        for collection_ref, idx in usages:
            collection = archive_set.get_resource_collection(collection_ref)
            if collection is None:
                continue
            if fallback is None:
                fallback = (collection, idx)
            if (collection.locations[idx]["archive_id"], 0) in archive_set.archives:
                return collection.resources[idx]
        if fallback is not None:
            collection, idx = fallback
            return collection.resources[idx]
        return None


# ---------------------------------------------------------------- texture
SRGB_MAP = {28: 29, 71: 72, 74: 75, 77: 78, 98: 99}
REGULAR_MAP = {v: k for k, v in SRGB_MAP.items()}


def dds_to_cdc_texture(data, original_format):
    magic = struct.unpack_from("<I", data, 0)[0]
    if magic != 0x20534444:
        raise ValueError("Not a valid DDS file")
    # DDS_HEADER after magic: size,flags,height,width,pitch,depth,mipmaps,
    # reserved[11], ddspf(size,flags,fourcc,bitcount,rmask,gmask,bmask,amask),
    # caps,caps2,caps3,caps4,reserved2  -> 124 bytes
    fields = struct.unpack_from("<31I", data, 4)
    height, width, mipmaps = fields[2], fields[3], fields[6]
    pf_flags, fourcc = fields[19], fields[20]
    bit_count, r_mask, g_mask, b_mask, a_mask = fields[21], fields[22], fields[23], fields[24], fields[25]
    pos = 4 + 124
    fmt = 0
    if pf_flags & 0x4:  # FOURCC
        if fourcc == 0x30315844:  # DX10
            fmt = struct.unpack_from("<I", data, pos)[0]
            pos += 20
        else:
            fourcc_str = struct.pack("<I", fourcc).decode("ascii", "replace")
            fmt = {"DXT1": 71, "DXT3": 74, "DXT5": 77, "BC4U": 80,
                   "ATI1": 80, "BC5U": 83}.get(fourcc_str, 0)
            if fmt == 0:
                raise ValueError(f'DDS format "{fourcc_str}" not recognized')
    elif pf_flags & 0x40:  # RGB
        if bit_count == 8 and r_mask == 0xFF:
            fmt = 61
        elif bit_count == 16 and r_mask == 0x00FF and g_mask == 0xFF00:
            fmt = 49
        elif bit_count == 32 and b_mask == 0xFF and g_mask == 0xFF00 and \
                r_mask == 0xFF0000 and a_mask == 0xFF000000:
            fmt = 87
        else:
            raise ValueError("DDS format not recognized")
    if fmt == 0:
        raise ValueError("Unsupported DDS format")
    if original_format in REGULAR_MAP:  # original is sRGB
        fmt = SRGB_MAP.get(fmt, fmt)
    tex_data = data[pos:]
    header = struct.pack("<IIIIHHHBBHBB", 0x39444350, fmt, len(tex_data), 0,
                         width, height, 1, 0, mipmaps & 0xFF, 0x27, 1, 0)
    assert len(header) == 0x1C
    return header + tex_data


def texture_format_of(data):
    if len(data) < 8:
        return 0
    return struct.unpack_from("<I", data, 4)[0]


# ---------------------------------------------------------------- resource reader
class ResourceReader:
    """Rise: WideExternalRefSize 0x10."""

    def __init__(self, data):
        self.data = data
        (self.num_internal, self.num_wide, self.num_int_patches,
         self.num_short_patches, self.num_packed) = struct.unpack_from("<5i", data, 0)
        self.ref_definitions_size = (20 + self.num_internal * 8 + self.num_wide * 0x10 +
                                     self.num_int_patches * 4 + self.num_short_patches * 8 +
                                     self.num_packed * 4)
        self._external_refs = None

    @property
    def external_refs(self):
        if self._external_refs is None:
            refs = []
            pos = 20 + self.num_internal * 8
            for _ in range(self.num_wide):
                _ref_offset, rtype, rid, _target = struct.unpack_from("<4i", self.data, pos)
                pos += 0x10
                refs.append(ResourceKey(rtype, 0, rid, FULL_LOCALE))
            pos += 4 * self.num_int_patches + 8 * self.num_short_patches
            for _ in range(self.num_packed):
                value = struct.unpack_from("<I", self.data, pos)[0]
                pos += 4
                rtype = value >> 25
                ref_offset = (value & 0x1FFFFFF) * 4
                rid = struct.unpack_from(
                    "<i", self.data, self.ref_definitions_size + ref_offset)[0] & 0x7FFFFFFF
                refs.append(ResourceKey(rtype, 0, rid, FULL_LOCALE))
            self._external_refs = refs
        return self._external_refs


# ---------------------------------------------------------------- mod package
class FolderModPackage:
    def __init__(self, name, folder_path, archive_set, usage_cache):
        self.name = name
        self.folder_path = folder_path
        self.archive_set = archive_set
        self.usage_cache = usage_cache
        self.resources = {}   # ResourceKey -> file path
        self.files = {}       # (hash, locale) -> file path
        self.duplicates = []
        self._converted_cache = {}
        game_file_locales = {}
        for file_key in archive_set.files:
            if file_key[1] != FULL_LOCALE:
                game_file_locales[file_key[0]] = \
                    file_key[1] if file_key[0] not in game_file_locales else None
        for root, dirs, filenames in os.walk(folder_path):
            dirs.sort()
            for filename in sorted(filenames):
                file_path = os.path.join(root, filename)
                resource_key = try_get_resource_key(file_path)
                if resource_key is not None:
                    if resource_key in self.resources:
                        self.duplicates.append(file_path)
                    self.resources[resource_key] = file_path
                    continue
                ext = os.path.splitext(filename)[1].lower()
                if ext in (".txt", ".png", ".drm", ".tmp"):
                    continue
                rel = os.path.relpath(file_path, folder_path).replace("/", "\\")
                name_hash = cdc_hash32(rel)
                locale = game_file_locales.get(name_hash)
                self.files[(name_hash, locale if locale is not None else FULL_LOCALE)] = file_path

    def open_resource_bytes(self, resource_key):
        file_path = self.resources.get(resource_key)
        if file_path is None:
            return None
        if resource_key in self._converted_cache:
            return self._converted_cache[resource_key]
        with open(file_path, "rb") as f:
            data = f.read()
        if resource_key.type == RT_TEXTURE and file_path.lower().endswith(".dds"):
            original = self.usage_cache.get_resource_descriptor(self.archive_set, resource_key)
            original_format = 0
            if original is not None and \
                    (original.archive_id, original.archive_sub_id) in self.archive_set.archives:
                original_format = texture_format_of(
                    self.archive_set.open_resource_bytes(original))
            else:
                # Original blob is in an archive outside the subset (or the
                # texture has no usage in subset collections), so the sRGB
                # flag cannot be read from the game. Infer from the file
                # name: diffuse (_d) and outfit icons are sRGB in this game;
                # normal/AO/mask/roughness maps are linear.
                stem = os.path.splitext(os.path.basename(file_path))[0]
                stem = re.sub(r"\.\d+$", "", stem)
                linear = any(s in stem for s in
                             ("_ao", "_n", "_r", "detailmask", "effectsmask"))
                if not linear:
                    original_format = 72  # any sRGB format triggers mapping
                print(f"WARNING: original texture {resource_key} ({stem}) not "
                      f"readable in subset; inferred "
                      f"{'linear' if linear else 'sRGB'}",
                      file=sys.stderr, flush=True)
            data = dds_to_cdc_texture(data, original_format)
        self._converted_cache[resource_key] = data
        return data

    def open_file_bytes(self, file_key):
        file_path = self.files.get(file_key)
        if file_path is None:
            return None
        with open(file_path, "rb") as f:
            return f.read()


class ResourceKeyLookup:
    def __init__(self, resource_keys):
        self.lookup = {}  # (type, id) -> [subtype, [locales]]
        for key in resource_keys:
            self.add(key)

    def add(self, key):
        info = self.lookup.setdefault((key.type, key.id), [key.subtype, []])
        if key.locale not in info[1]:
            info[1].append(key.locale)

    def __contains__(self, key):
        info = self.lookup.get((key.type, key.id))
        return info is not None and key.locale in info[1]

    def get_subtype(self, rtype, rid):
        info = self.lookup.get((rtype, rid))
        return info[0] if info else None

    def get_locales(self, rtype, rid):
        info = self.lookup.get((rtype, rid))
        return info[1] if info else None

    def __iter__(self):
        for (rtype, rid), (subtype, locales) in self.lookup.items():
            for locale in locales:
                yield ResourceKey(rtype, subtype, rid, locale)


# ---------------------------------------------------------------- installer
def might_have_ref_definitions(resource_key):
    return resource_key.type not in (RT_TEXTURE, RT_SHADERLIB, RT_SOUNDBANK)


class ModInstaller:
    def __init__(self, archive_set, game_usage_cache):
        self.archive_set = archive_set
        self.game_usage_cache = game_usage_cache
        self._external_memo = {}

    def install(self, mod_package, version, archive_id, report):
        self._external_memo.clear()
        archive_set = self.archive_set
        full_cache = ResourceUsageCache(self.game_usage_cache)
        mod_archives = [a for a in archive_set.archives.values() if a.mod_name is not None]
        for arch in mod_archives:
            full_cache.add_archive(arch, archive_set)

        mod_resource_keys = ResourceKeyLookup(mod_package.resources.keys())
        mod_resource_usages = {}
        not_found = []
        for key in mod_resource_keys:
            if key.locale == FULL_LOCALE:
                usages = full_cache.get_usages_by_type_id(archive_set, key.type, key.id)
            else:
                usages = full_cache.get_usages(archive_set, key)
            if usages:
                mod_resource_usages[key] = usages
            else:
                not_found.append(key)
        report["resources_not_found"] = [str(k) for k in not_found]
        report["resources_found"] = len(mod_resource_usages)

        mod_collections = {}
        for usages in mod_resource_usages.values():
            for collection_ref, _idx in usages:
                if collection_ref.key not in mod_collections:
                    mod_collections[collection_ref.key] = \
                        archive_set.get_resource_collection(collection_ref)
        report["collections_copied"] = len(mod_collections)

        collection_items = {
            key: [(mod_collections[ref.key], idx) for ref, idx in usages]
            for key, usages in mod_resource_usages.items()
        }

        resources_to_add = self._get_resources_to_add(
            mod_package, mod_resource_keys, full_cache, report)
        self._add_resources_to_collections(
            mod_collections, collection_items, resources_to_add, full_cache, report)

        file_keys = list(mod_collections.keys()) + list(mod_package.files.keys())
        max_files = len(file_keys)
        archive = archive_set.create_mod_archive(mod_package.name, max_files,
                                                 version, archive_id)
        try:
            replaced = self._add_resources_to_archive(
                archive, mod_package, collection_items, report)
            report["resources_written"] = replaced
            self._add_files_to_archive(archive, mod_package, mod_collections)
        except Exception:
            archive.close_streams()
            for path in (archive.metadata.file_path, archive.base_path):
                if os.path.exists(path):
                    os.remove(path)
            raise
        archive.close_streams()
        archive_set.add(archive, self.game_usage_cache, report)
        archive_set.close_streams()
        return archive

    def _get_resources_to_add(self, mod_package, mod_resource_keys, full_cache, report):
        resources_to_add = {}
        for mod_key in mod_resource_keys:
            external = set()
            self._collect_external(mod_package, mod_resource_keys, mod_key,
                                   external, full_cache)
            if not external:
                continue
            for collection_ref, _idx in full_cache.get_usages(self.archive_set, mod_key):
                resources_to_add.setdefault(collection_ref.key, set()).update(external)
        report["external_resources_referenced"] = sorted(
            {str(k) for keys in resources_to_add.values() for k in keys})
        return resources_to_add

    def _collect_external(self, mod_package, mod_resource_keys, resource_key,
                          all_external, full_cache):
        if not might_have_ref_definitions(resource_key):
            return
        resource = full_cache.get_resource_descriptor(self.archive_set, resource_key)
        if resource is not None and (resource.ref_definitions_size or 0) == 0:
            return
        if resource_key in mod_resource_keys:
            data = mod_package.open_resource_bytes(resource_key)
        elif resource is not None:
            try:
                data = self.archive_set.open_resource_bytes(resource)
            except Exception:
                return
        else:
            return
        if data is None or len(data) < 20:
            return
        memo_key = (resource_key, resource_key in mod_resource_keys)
        if memo_key in self._external_memo:
            external_keys = self._external_memo[memo_key]
        else:
            try:
                reader = ResourceReader(data)
                external_keys = []
                for ref in reader.external_refs:
                    for key in self._locale_specific(ref, mod_resource_keys, full_cache):
                        external_keys.append(self._with_subtype(key, mod_resource_keys))
            except Exception as exc:
                report_note = f"external refs parse failed for {resource_key}: {exc}"
                print("WARNING:", report_note, file=sys.stderr, flush=True)
                return
            self._external_memo[memo_key] = external_keys
        for external_key in external_keys:
            if resource_key.subtype == SUB_MODEL and external_key.type == RT_MODEL:
                continue
            if external_key not in all_external:
                all_external.add(external_key)
                self._collect_external(mod_package, mod_resource_keys, external_key,
                                       all_external, full_cache)

    @staticmethod
    def _locale_specific(resource_key, mod_resource_keys, full_cache):
        if resource_key.locale != FULL_LOCALE:
            return [resource_key]
        cache_locales = full_cache.get_locales(resource_key.type, resource_key.id) or []
        mod_locales = mod_resource_keys.get_locales(resource_key.type, resource_key.id) or []
        if not cache_locales and not mod_locales:
            return [resource_key]
        return [ResourceKey(resource_key.type, resource_key.subtype, resource_key.id, loc)
                for loc in dict.fromkeys(list(cache_locales) + list(mod_locales))]

    @staticmethod
    def _with_subtype(resource_key, mod_resource_keys):
        if resource_key.type == RT_TEXTURE:
            return ResourceKey(RT_TEXTURE, SUB_TEXTURE, resource_key.id, resource_key.locale)
        if resource_key.type == RT_MODEL:
            subtype = mod_resource_keys.get_subtype(resource_key.type, resource_key.id)
            if subtype is not None:
                return ResourceKey(resource_key.type, subtype, resource_key.id,
                                   resource_key.locale)
        return resource_key

    def _add_resources_to_collections(self, mod_collections, collection_items,
                                      resources_to_add, full_cache, report):
        added = 0
        for collection_key, resource_keys in resources_to_add.items():
            mod_collection = mod_collections.get(collection_key)
            if mod_collection is None:
                continue
            for resource_key in resource_keys:
                if mod_collection.contains(resource_key):
                    continue
                new_idx = -1
                usages = full_cache.get_usages(self.archive_set, resource_key)
                if usages:
                    source_collection = self.archive_set.get_resource_collection(usages[0][0])
                    if source_collection is not None:
                        new_idx = mod_collection.add_from(source_collection, usages[0][1])
                        added += 1
                collection_items.setdefault(resource_key, []).append(
                    (mod_collection, new_idx))
        report["external_resources_added_to_collections"] = added

    def _add_resources_to_archive(self, archive, mod_package, collection_items, report):
        decompression_offset = 0
        written = 0
        for mod_key, items in collection_items.items():
            data = mod_package.open_resource_bytes(mod_key)
            if data is None:
                continue
            ref_definitions_size = None
            if might_have_ref_definitions(mod_key):
                existing = items[0][0].resources[items[0][1]] if items[0][1] >= 0 else None
                if existing is None or (existing.ref_definitions_size or 0) > 0:
                    ref_definitions_size = ResourceReader(data).ref_definitions_size
            blob = archive.add_resource(data)
            new_desc = ResourceDesc(
                archive_id=blob.archive_id, archive_sub_id=blob.archive_sub_id,
                archive_part=blob.archive_part, offset=blob.offset, length=blob.length,
                type=mod_key.type, subtype=mod_key.subtype, id=mod_key.id,
                locale=mod_key.locale, decompression_offset=decompression_offset,
                ref_definitions_size=ref_definitions_size,
                body_size=len(data) - (ref_definitions_size or 0))
            for collection, idx in items:
                if idx < 0:
                    collection.add(new_desc)
                else:
                    collection.set(idx, new_desc)
            decompression_offset += len(data)
            decompression_offset = (decompression_offset + 0xF) & ~0xF
            written += 1
        return written

    @staticmethod
    def _add_files_to_archive(archive, mod_package, mod_collections):
        files = {}
        for file_key in mod_package.files:
            files[file_key] = ("package", file_key)
        for collection in mod_collections.values():
            files[(collection.name_hash, collection.locale)] = ("collection", collection)
        for file_key in sorted(files.keys()):
            kind, value = files[file_key]
            if kind == "package":
                data = mod_package.open_file_bytes(file_key)
                if data is not None:
                    archive.add_file(file_key[0], file_key[1], data)
            else:
                archive.add_file(value.name_hash, value.locale, value.write())


# ---------------------------------------------------------------- main
BASE = os.environ.get("ROTTR_MODS_BASE", os.path.expanduser("~/rottr-mods"))


def load_game_archives(hash_lookup):
    archives = []
    for tiger in ("bigfile.update3.000.000.tiger",
                  "bigfile.dlc.mode.endurance.000.000.tiger"):
        base = os.path.join(BASE, "game", tiger)
        nfo = base.replace(".000.tiger", ".000.nfo")
        metadata = ArchiveMetaData.load(nfo)
        archives.append(Archive.open(base, metadata, hash_lookup))
    return archives


def known_archive_ids():
    ids = set()
    nfo_dir = os.path.join(BASE, "nfo")
    for name in os.listdir(nfo_dir):
        if name.endswith(".nfo"):
            ids.add(ArchiveMetaData.load(os.path.join(nfo_dir, name)).dlc_index)
    return ids


def verify_archive(tiger_path, hash_lookup, mod_package, expected_archive_id):
    """Reopen generated archive; check collections and replaced resources."""
    nfo_path = tiger_path.replace(".000.tiger", ".000.nfo")
    metadata = ArchiveMetaData.load(nfo_path)
    archive = Archive.open(tiger_path, metadata, hash_lookup)
    assert archive.id == expected_archive_id, (archive.id, expected_archive_id)
    assert metadata.package_id == expected_archive_id
    assert metadata.dlc_index == expected_archive_id
    collections = 0
    replaced = {}
    total_resources = 0
    for file_desc in archive.files:
        collection = archive.get_resource_collection(file_desc)
        if collection is None:
            continue
        collections += 1
        for resource in collection.resources:
            total_resources += 1
            if resource.archive_id == archive.id:
                data = archive.open_resource_bytes(resource)
                expected_len = (resource.ref_definitions_size or 0) + resource.body_size
                assert len(data) == expected_len, (resource.key, len(data), expected_len)
                replaced.setdefault(resource.key, []).append(
                    (hashlib.sha256(data).hexdigest(), len(data)))
    # Compare against mod source bytes (converted where applicable)
    mismatches = []
    matched = 0
    for key, entries in replaced.items():
        source = mod_package.open_resource_bytes(key) if mod_package else None
        if source is None:
            continue
        source_hash = hashlib.sha256(source).hexdigest()
        if all(h == source_hash and size == len(source) for h, size in entries):
            matched += 1
        else:
            mismatches.append(str(key))
    archive.close_streams()
    return {
        "file": os.path.basename(tiger_path),
        "size": os.path.getsize(tiger_path),
        "nfo_size": os.path.getsize(nfo_path),
        "version": metadata.version,
        "package": metadata.package_id,
        "dlcindex": metadata.dlc_index,
        "name": metadata.name,
        "custom": metadata.custom_entries,
        "files_in_archive": len(archive.files),
        "collections": collections,
        "resources_total_in_collections": total_resources,
        "replaced_resource_keys": len(replaced),
        "replaced_usages": sum(len(v) for v in replaced.values()),
        "matched_source_bytes": matched,
        "mismatches": mismatches,
    }


def main():
    hash_lookup = HashLookup(os.path.join(
        BASE, "reboot-tools-src", "Extractor", "ROTR_PC_Release.list"))
    output_folder = os.path.join(BASE, "output")
    os.makedirs(output_folder, exist_ok=True)
    known_ids = known_archive_ids()
    print("known archive ids from nfo:", sorted(known_ids))

    game_archives = load_game_archives(hash_lookup)
    for arch in game_archives:
        print(f"game archive {os.path.basename(arch.base_path)} id={arch.id} "
              f"parts={arch.num_parts} files={len(arch.files)} "
              f"version={arch.metadata.version} package={arch.metadata.package_id}")
    archive_set = ArchiveSet(game_archives, output_folder, hash_lookup, known_ids)
    print("archive set files:", len(archive_set.files))

    game_cache = ResourceUsageCache()
    num_collections = game_cache.add_archive_set(archive_set)
    print(f"usage cache: {num_collections} collections, "
          f"{len(game_cache.usages)} resource keys")

    mods = [
        ("example_outfit_mod_a",
         os.path.join(BASE, "mods-src", "example-a"), 4, 251),
        ("example_outfit_mod_b",
         os.path.join(BASE, "mods-src", "example-b"), 5, 252),
    ]
    installer = ModInstaller(archive_set, game_cache)
    results = []
    for mod_name, folder, version, archive_id in mods:
        report = {"descriptor_rewrites_to_mod": 0,
                  "descriptor_rewrites_missing_archive": 0,
                  "collections_rewritten_in_place": 0}
        package = FolderModPackage(mod_name, folder, archive_set, game_cache)
        print(f"\n=== {mod_name}: {len(package.resources)} resources, "
              f"{len(package.files)} plain files, duplicates={package.duplicates}")
        archive = installer.install(package, version, archive_id, report)
        print("install report:", {k: v for k, v in report.items()
                                  if k != "external_resources_referenced"})
        print("external referenced:", len(report.get("external_resources_referenced", [])))
        verification = verify_archive(archive.base_path, hash_lookup, package, archive_id)
        print("verification:", verification)
        results.append((mod_name, report, verification))
    return results


if __name__ == "__main__":
    main()
