import type { AnimationIR, NbtPatchIR } from "../domain/animationIR";
import type { ConversionAnimation, ConversionDocument } from "../domain/conversionDocument";
import { referencedItemModelResources } from "../domain/generatedResource";
import { minecraftVersionProfile } from "../format/minecraftVersionProfiles";
import { readBlockState, readDisplayNbt, writeBlockState, writeDisplayNbt } from "../format/minecraftData";
import { parseSnbtCompound } from "../format/snbt";
import type { AnimationJson } from "../format/animation";
import { EMOTE_SCHEMA_VERSION } from "../format/emote";
import { removeRedundantKeyframes, removeTinyStaticNodes } from "./animationOptimization";

// Compile a copy so output-only fitting and pruning leave the editable document unchanged.
export function compileAnimation(
  document: ConversionDocument, entry: ConversionAnimation, standalone?: boolean,
): { animation: AnimationJson; generatedResourceReferences: ReadonlySet<string> } {
  const nodeIds = new Set(entry.nodeIds);
  for (const track of entry.clip.tracks) nodeIds.add(track.target.node);
  for (const events of Object.values(entry.clip.events ?? {})) {
    for (const event of events ?? []) {
      if (event.source.type === "node") nodeIds.add(event.source.node);
      if (event.origin.type === "node") nodeIds.add(event.origin.node);
    }
  }
  for (const id of nodeIds) {
    const node = document.nodes[id];
    if (node?.parent) nodeIds.add(node.parent);
  }
  const ir: AnimationIR = structuredClone({
    id: entry.id, metadata: entry.metadata, settings: entry.settings, callbacks: entry.callbacks, skin: entry.skin,
    nodes: Object.fromEntries([...nodeIds].map((id) => [id, document.nodes[id]])),
    animation: entry.clip,
    resources: entry.resources, source: entry.source, target_minecraft_version: document.targetMinecraftVersion,
  });
  if (standalone !== undefined) ir.settings = { ...ir.settings, standalone };
  ir.animation.tracks = ir.animation.tracks.filter((track) => track.channel !== "nbt"
    || !track.target.attachment || ir.nodes[track.target.node]?.attachments?.[track.target.attachment]?.type !== "player_skin");
  for (const candidate of Object.values(document.skinCandidates)) {
    const node = ir.nodes[candidate.nodeId];
    const attachment = node?.attachments?.[candidate.attachmentId];
    if (attachment?.type !== "player_skin" || !candidate.fittingOperation) continue;
    const fitting = structuredClone(candidate.fittingOperation);
    if (Object.keys(node.attachments!).length === 1 && !Object.values(ir.nodes).some((child) => child.parent === candidate.nodeId)) {
      node.transform = [...(node.transform ?? []), fitting];
      continue;
    }
    const baseId = `${candidate.nodeId}__skin_${candidate.attachmentId}`;
    let childId = baseId;
    let suffix = 2;
    while (ir.nodes[childId] || document.nodes[childId]) childId = `${baseId}_${suffix++}`;
    ir.nodes[childId] = { parent: candidate.nodeId, transform: [fitting], attachments: { [candidate.attachmentId]: attachment } };
    delete node.attachments![candidate.attachmentId];
    for (const track of ir.animation.tracks) {
      if (track.target.node === candidate.nodeId && track.target.attachment === candidate.attachmentId) track.target.node = childId;
    }
    for (const events of Object.values(ir.animation.events ?? {})) {
      for (const event of events ?? []) {
        if (event.source.type === "node" && event.source.node === candidate.nodeId && event.source.attachment === candidate.attachmentId) {
          event.source.node = childId;
        }
      }
    }
  }
  const profile = minecraftVersionProfile(document.targetMinecraftVersion);
  function formatDisplaySnbt(value: string): string {
    try {
      const patch = readDisplayNbt(value);
      return patch.blockState ? writeDisplayNbt(patch, profile) : value;
    } catch {
      return value;
    }
  }
  for (const node of Object.values(ir.nodes)) {
    for (const attachment of Object.values(node.attachments ?? {})) {
      if (attachment.type === "player_skin") {
        delete attachment.entity_snbt;
        continue;
      }
      if (attachment.type === "block_display" && typeof attachment.block_state_snbt === "string" && attachment.block_state_snbt.trim()) {
        try {
          if (!parseSnbtCompound(attachment.block_state_snbt).some((field) => field.name === profile.blockState.idKey)) {
            attachment.block_state_snbt = writeBlockState(readBlockState(attachment.block_state_snbt), profile);
          }
        } catch {
          // Leave unparseable input for the mod loader.
        }
      }
      if (attachment.entity_snbt) attachment.entity_snbt = formatDisplaySnbt(attachment.entity_snbt);
    }
  }
  for (const track of ir.animation.tracks) {
    if (track.channel !== "nbt" || track.driver.type !== "state") continue;
    for (const key of track.driver.keys) {
      const patch = key.value as NbtPatchIR;
      if (typeof patch.merge === "string") patch.merge = formatDisplaySnbt(patch.merge);
    }
  }
  removeRedundantKeyframes(ir);
  removeTinyStaticNodes(ir);
  const generatedResourceReferences = new Set([...referencedItemModelResources(ir)].filter((path) => document.resources.has(path)));
  return { animation: { ...ir, type: "animation", schema_version: EMOTE_SCHEMA_VERSION }, generatedResourceReferences };
}
