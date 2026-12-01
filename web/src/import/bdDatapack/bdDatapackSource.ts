import { unzipSync } from "fflate";
import type { BlockStateData, DisplayNbtPatch, ItemStackData } from "../../domain/minecraftData";
import type { Matrix16 } from "../../domain/matrix";
import { readBlockState, readDisplayNbt, readItemStack } from "../../format/minecraftData";
import { asMatrix16, IDENTITY_MATRIX } from "../../format/matrix";
import { normalizeResourceLocation } from "../../format/resourceLocation";
import {
  findMatchingSnbtDelimiter,
  omitSnbtFields,
  parseSnbtCompound,
  readSnbtRawField,
  readSnbtStringField,
  serializeSnbtCompound,
  splitSnbtTopLevel,
} from "../../format/snbt";
import type { ImportInput } from "../input";
import { cachedInputValue } from "../common/inputCache";
import { skippedAnimationIssue, type ConversionIssue } from "../../foundation/diagnostics";

const decoder = new TextDecoder();
const TICKS_PER_BD_FRAME = 2;
const MAX_ARCHIVE_ENTRY_BYTES = 64 * 1024 * 1024;
const CREATE_PATH = /^data\/([^/]+)\/functions?\/_\/create\.mcfunction$/;
const KEYFRAME_PATH = /^data\/([^/]+)\/functions?\/k\/([^/]+)\/keyframe_(\d+)\.mcfunction$/;
const OWNED_DISPLAY_FIELDS = new Set([
  "id", "Tags", "Passengers", "transformation", "interpolation_duration", "start_interpolation",
  "item", "item_display", "block_state", "text",
]);

interface BdDatapackArchive {
  files: Map<string, string>;
  namespace: string;
  createFunction: string;
}

interface BdSourceDisplayBase {
  id: string;
  tag: string;
  originalSnbt: string;
  defaultMatrix: Matrix16;
  interpolationDurationTicks?: number;
  interpolationDelayTicks?: number;
  entitySnbt?: string;
}

export type BdSourceDisplay =
  | (BdSourceDisplayBase & { type: "anchor" })
  | (BdSourceDisplayBase & { type: "item_display"; initialPayload: string; itemStack: ItemStackData; displayContext: string })
  | (BdSourceDisplayBase & { type: "block_display"; initialPayload: string; blockState: BlockStateData })
  | (BdSourceDisplayBase & { type: "text_display"; initialPayload: string; text: unknown });

export interface BdSourceTransformFrame {
  tick: number;
  matrix: Matrix16;
  interpolation: { type: "step" } | { type: "linear"; durationTicks: number };
  interpolationDelayTicks?: number;
}

export interface BdSourceNbtFrame {
  tick: number;
  value: DisplayNbtPatch;
}

export interface BdSourceAnimation {
  name: string;
  durationTicks: number;
  transforms: Record<string, BdSourceTransformFrame[]>;
  nbt: Record<string, BdSourceNbtFrame[]>;
  unresolvedCommands: { tick: number; command: string; sourcePath: string }[];
}

export interface BdDatapackSource {
  namespace: string;
  displays: BdSourceDisplay[];
  animations: BdSourceAnimation[];
  droppedCamera: boolean;
  diagnostics: ConversionIssue[];
}

export function readBdDatapackSource(input: ImportInput): BdDatapackSource {
  return cachedInputValue(input, "bd_datapack_source", () => {
    const archive = readArchive(input);
    const displays = readDisplays(archive.createFunction, archive.namespace);
    const animationData = readAnimations(archive, displays);
    if (animationData.animations.length === 0) {
      const reasons = animationData.diagnostics.map((issue) => issue.message).join(" ");
      throw new Error(`BD Engine datapack does not contain importable animations.${reasons ? ` ${reasons}` : ""}`);
    }
    return { namespace: archive.namespace, displays, ...animationData };
  });
}

function readArchive(input: ImportInput): BdDatapackArchive {
  if (!hasZipHeader(input.bytes)) throw new Error("BD Engine datapack is not a ZIP archive.");
  const files = new Map<string, string>();
  let entries: Record<string, Uint8Array>;
  try {
    entries = unzipSync(input.bytes, {
      filter: (entry) => entry.originalSize <= MAX_ARCHIVE_ENTRY_BYTES
        && (CREATE_PATH.test(entry.name) || KEYFRAME_PATH.test(entry.name)),
    });
  } catch (error) {
    throw new Error("BD Engine datapack ZIP could not be read.", { cause: error });
  }
  for (const [path, bytes] of Object.entries(entries)) files.set(path.replaceAll("\\", "/"), decoder.decode(bytes));
  const creates = [...files.keys()].flatMap((path) => {
    const match = CREATE_PATH.exec(path);
    return match ? [{ path, namespace: match[1] }] : [];
  });
  if (creates.length !== 1) throw new Error(`BD Engine datapack must contain exactly one create function; found ${creates.length}.`);
  const create = creates[0];
  const createFunction = files.get(create.path)!;
  if (![...files.keys()].some((path) => KEYFRAME_PATH.test(path))) {
    throw new Error("BD Engine datapack does not contain keyframes.");
  }
  return { files, namespace: create.namespace, createFunction };
}

function hasZipHeader(bytes: Uint8Array): boolean {
  return bytes.length >= 4 && bytes[0] === 0x50 && bytes[1] === 0x4b
    && ((bytes[2] === 0x03 && bytes[3] === 0x04) || (bytes[2] === 0x05 && bytes[3] === 0x06));
}

function readDisplays(createFunction: string, namespace: string): BdSourceDisplay[] {
  const found: { index: number; display: BdSourceDisplay }[] = [];
  const entityStart = /\{\s*id\s*:\s*["'](?:minecraft:)?([A-Za-z0-9_.:-]+)["']/g;
  for (const match of createFunction.matchAll(entityStart)) {
    const start = match.index!;
    const end = findMatchingSnbtDelimiter(createFunction, start, "{", "}");
    const compound = createFunction.slice(start, end + 1);
    const tag = readStringList(readSnbtRawField(compound, "Tags"))
      .find((value) => new RegExp(`^${escapeRegExp(namespace)}_(\\d+)$`).test(value));
    if (!tag) continue;
    const index = Number(new RegExp(`^${escapeRegExp(namespace)}_(\\d+)$`).exec(tag)![1]);
    const display = readDisplay(`display_${index}`, tag, match[1], compound);
    found.push({ index, display });
  }
  found.sort((first, second) => first.index - second.index);
  const tags = new Set<string>();
  for (const { display } of found) {
    if (tags.has(display.tag)) throw new Error(`BD Engine datapack contains duplicate display tag ${display.tag}.`);
    tags.add(display.tag);
  }
  return found.map(({ display }) => display);
}

function readDisplay(id: string, tag: string, type: string, compound: string): BdSourceDisplay {
  const transformation = readSnbtRawField(compound, "transformation");
  const unknownType = !["item_display", "block_display", "text_display"].includes(type);
  const defaultMatrix = unknownType && !transformation ? IDENTITY_MATRIX : readMatrix(transformation, `${id} create transformation`);
  const entitySnbt = omitSnbtFields(compound, OWNED_DISPLAY_FIELDS);
  const common = { id, tag, originalSnbt: compound, defaultMatrix, interpolationDurationTicks: readIntegerField(compound, "interpolation_duration", 0),
    interpolationDelayTicks: readIntegerField(compound, "start_interpolation", 0), ...(entitySnbt ? { entitySnbt } : {}) };
  if (unknownType) return { ...common, type: "anchor" };
  if (type === "item_display") {
    const item = readSnbtRawField(compound, "item");
    if (!item) throw new Error(`BD Engine datapack node ${id} does not contain an item.`);
    return {
      ...common,
      type: "item_display",
      initialPayload: item,
      itemStack: readItemStack(item),
      displayContext: readSnbtStringField(compound, "item_display") ?? readBareField(compound, "item_display") ?? "none",
    };
  }
  if (type === "block_display") {
    const blockState = readSnbtRawField(compound, "block_state");
    if (!blockState) throw new Error(`BD Engine datapack node ${id} does not contain block_state.`);
    return { ...common, type: "block_display", initialPayload: blockState, blockState: readBlockState(blockState) };
  }
  const rawText = readSnbtRawField(compound, "text");
  if (!rawText) throw new Error(`BD Engine datapack node ${id} does not contain text.`);
  const text = readSnbtStringField(compound, "text") ?? readBareField(compound, "text") ?? "";
  return { ...common, type: "text_display", initialPayload: rawText, text: parseText(text) };
}

function readAnimations(
  archive: BdDatapackArchive,
  displays: readonly BdSourceDisplay[],
): Pick<BdDatapackSource, "animations" | "droppedCamera" | "diagnostics"> {
  const keyframesByAnimation = new Map<string, { index: number; path: string; content: string }[]>();
  for (const [path, content] of archive.files) {
    const match = KEYFRAME_PATH.exec(path);
    if (!match || match[1] !== archive.namespace) continue;
    const frames = keyframesByAnimation.get(match[2]) ?? [];
    frames.push({ index: Number(match[3]), path, content });
    keyframesByAnimation.set(match[2], frames);
  }
  const displayByTag = new Map(displays.map((display) => [display.tag, display]));
  let droppedCamera = false;
  const diagnostics: ConversionIssue[] = [];
  const animations = [...keyframesByAnimation.entries()].sort(([first], [second]) => first.localeCompare(second)).flatMap(([name, frames]) => {
    try {
      let animationDroppedCamera = false;
      frames.sort((first, second) => first.index - second.index);
      const transforms = Object.fromEntries(displays.map((display) => [display.id, [] as BdSourceTransformFrame[]]));
      const nbt = Object.fromEntries(displays.map((display) => [display.id, [] as BdSourceNbtFrame[]]));
      const currentPayloadByTag = new Map(displays.flatMap((display) => display.type === "anchor" ? [] : [[display.tag, display.initialPayload] as const]));
      const currentTransformByTag = new Map(displays.map((display) => [display.tag, display.defaultMatrix]));
      const interpolationDurationTicksByTag = new Map(displays.map((display) => [display.tag, display.interpolationDurationTicks ?? 0]));
      const unresolvedCommands: BdSourceAnimation["unresolvedCommands"] = [];
      for (const frame of frames) {
        const lines = frame.content.split(/\r?\n/).map((value) => value.trim()).filter(Boolean);
        const rawPatches = new Map<string, Map<string, string>>();
        for (const line of lines) {
          if (line.startsWith("#") || line.startsWith("schedule function ")) continue;
          if (line.includes(`tag=${archive.namespace}_camera`)) {
            animationDroppedCamera = true;
            continue;
          }
          const merge = /^data merge entity @e\[([^\]]+)]\s+(\{.*})$/.exec(line);
          const skin = /^data modify entity @e\[([^\]]+)]\s+item set value\s+(\{.*})$/.exec(line);
          const selector = merge?.[1] ?? skin?.[1];
          const tag = selector ? /(?:^|,)tag=([^,\]]+)/.exec(selector)?.[1] : undefined;
          const display = tag ? displayByTag.get(tag) : undefined;
          if (skin && display?.type === "item_display") {
            const item = readItemStack(skin[2]);
            if (normalizeResourceLocation(item.id) === "minecraft:player_head" && item.components?.some((component) => component.name === "minecraft:profile")) continue;
          }
          if (!merge || !tag || !display) {
            unresolvedCommands.push({ tick: frame.index * TICKS_PER_BD_FRAME, command: line, sourcePath: frame.path });
            diagnostics.push({ severity: "warning", code: "bd_datapack_command_approximated", message: `${name} at ${frame.index * TICKS_PER_BD_FRAME}t: an uninterpreted command was kept; execution context may differ. Review and edit the event.`, sourcePath: frame.path });
            continue;
          }
          const payloadField = display.type === "item_display" ? ["item"] : display.type === "block_display" ? ["block_state"] : display.type === "text_display" ? ["text"] : [];
          const extra = omitSnbtFields(merge[2], new Set(["transformation", "interpolation_duration", "start_interpolation", ...payloadField]));
          if (extra) {
            const patch = rawPatches.get(display.id) ?? new Map<string, string>();
            for (const field of parseSnbtCompound(extra)) patch.set(field.name, field.value);
            rawPatches.set(display.id, patch);
          }
          if (display.type === "anchor") continue;
          const payloadUpdate = readDisplayPayloadUpdate(display, merge[2]);
          if (!payloadUpdate) continue;
          const mergedPayload = mergeSnbtValue(currentPayloadByTag.get(tag)!, payloadUpdate);
          setNbtFrame(nbt[display.id], frame.index * TICKS_PER_BD_FRAME, display, mergedPayload);
          currentPayloadByTag.set(tag, mergedPayload);
        }
        for (const [id, patch] of rawPatches) {
          const tick = frame.index * TICKS_PER_BD_FRAME;
          const previous = nbt[id].at(-1);
          const value = previous?.tick === tick ? previous.value : { rawFields: [] };
          const fields = new Map(value.rawFields.map((field) => [field.name, field.value]));
          for (const [name, rawValue] of patch) fields.set(name, rawValue);
          const next = { tick, value: { ...value, rawFields: [...fields].map(([name, rawValue]) => ({ name, value: rawValue })) } };
          if (previous?.tick === tick) nbt[id][nbt[id].length - 1] = next;
          else nbt[id].push(next);
        }
        for (const line of lines) {
          if (line.startsWith("#") || line.startsWith("schedule function ") || line.includes(`tag=${archive.namespace}_camera`)) continue;
          const merge = /^data merge entity @e\[([^\]]+)]\s+(\{.*})$/.exec(line);
          if (!merge) continue;
          const matrix = readSnbtRawField(merge[2], "transformation");
          const durationField = readSnbtRawField(merge[2], "interpolation_duration");
          const startField = readSnbtRawField(merge[2], "start_interpolation");
          if (!matrix && !durationField && !startField) continue;
          const tag = /(?:^|,)tag=([^,\]]+)/.exec(merge[1])?.[1];
          const display = tag ? displayByTag.get(tag) : undefined;
          if (!display) continue;
          const durationTicks = readIntegerField(merge[2], "interpolation_duration", interpolationDurationTicksByTag.get(tag!)!);
          interpolationDurationTicksByTag.set(tag!, durationTicks);
          if (matrix) currentTransformByTag.set(tag!, readMatrix(matrix, `${frame.path} ${display.id} transformation`));
          transforms[display.id].push({
            tick: frame.index * TICKS_PER_BD_FRAME,
            matrix: currentTransformByTag.get(tag!)!,
            interpolation: durationTicks === 0 ? { type: "step" } : { type: "linear", durationTicks },
            ...(startField ? { interpolationDelayTicks: readIntegerField(merge[2], "start_interpolation", 0) } : {}),
          });
        }
      }
      const durationTicks = (frames.at(-1)!.index + 1) * TICKS_PER_BD_FRAME;
      droppedCamera ||= animationDroppedCamera;
      return [{
        name,
        durationTicks,
        transforms,
        nbt,
        unresolvedCommands,
      }];
    } catch (reason) {
      diagnostics.push(skippedAnimationIssue(name, `data/${archive.namespace}/function/k/${name}`, reason));
      return [];
    }
  });
  return { animations, droppedCamera, diagnostics };
}

function readDisplayPayloadUpdate(display: Exclude<BdSourceDisplay, { type: "anchor" }>, compound: string): string | null {
  if (display.type === "item_display") return readSnbtRawField(compound, "item");
  if (display.type === "block_display") return readSnbtRawField(compound, "block_state");
  return readSnbtRawField(compound, "text");
}

function setNbtFrame(frames: BdSourceNbtFrame[], tick: number, display: Exclude<BdSourceDisplay, { type: "anchor" }>, payload: string): void {
  if (frames.length === 0) frames.push({ tick: 0, value: readDisplayNbt(displayPayloadNbt(display, display.initialPayload)) });
  const frame = { tick, value: readDisplayNbt(displayPayloadNbt(display, payload)) };
  if (frames.at(-1)!.tick === tick) frames[frames.length - 1] = frame;
  else frames.push(frame);
}

function displayPayloadNbt(display: Exclude<BdSourceDisplay, { type: "anchor" }>, payload: string): string {
  if (display.type === "item_display") return serializeSnbtCompound([["item", payload]]);
  if (display.type === "block_display") return serializeSnbtCompound([["block_state", payload]]);
  return serializeSnbtCompound([["text", payload]]);
}

function mergeSnbtValue(current: string, update: string): string {
  if (!current.startsWith("{") || !current.endsWith("}") || !update.startsWith("{") || !update.endsWith("}")) return update;
  const fields = new Map(parseSnbtCompound(current).map((field) => [field.name, field.value]));
  for (const field of parseSnbtCompound(update)) {
    const previous = fields.get(field.name);
    fields.set(field.name, previous ? mergeSnbtValue(previous, field.value) : field.value);
  }
  return serializeSnbtCompound(fields);
}

function readMatrix(raw: string | null, label: string): Matrix16 {
  if (!raw?.startsWith("[") || !raw.endsWith("]")) throw new Error(`${label} must be an SNBT list.`);
  return asMatrix16(splitSnbtTopLevel(raw.slice(1, -1)).map((value) => Number(value.replace(/[bBsSlLfFdD]$/, ""))), label);
}

function readStringList(raw: string | null): string[] {
  if (!raw?.startsWith("[") || !raw.endsWith("]")) return [];
  return splitSnbtTopLevel(raw.slice(1, -1)).flatMap((value) => {
    try {
      const parsed = JSON.parse(value) as unknown;
      return typeof parsed === "string" ? [parsed] : [];
    } catch {
      return value.startsWith("'") && value.endsWith("'") ? [value.slice(1, -1)] : [];
    }
  });
}

function readBareField(compound: string, name: string): string | null {
  const raw = readSnbtRawField(compound, name);
  return raw && /^[A-Za-z0-9._+-]+$/.test(raw) ? raw : null;
}

function readIntegerField(compound: string, name: string, fallback: number): number {
  const raw = readSnbtRawField(compound, name);
  if (raw == null) return fallback;
  return Number(raw.replace(/[bBsSlL]$/, ""));
}

function parseText(value: string): unknown {
  try {
    return JSON.parse(value) as unknown;
  } catch {
    return { text: value };
  }
}

function escapeRegExp(value: string): string {
  return value.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}
