import type { ConversionIssue } from "../foundation/diagnostics";
import type { PlayerSkinPart } from "./player";
import { attachmentTargetId, orderedNodeIds, type AnimationIR, type AttachmentIR, type ClipIR, type NodeIR, type TransformOperationIR } from "./animationIR";
import { normalizeAnimationTimes, remapClip } from "./animationIRConversion";
import { sanitizeNamespace, sanitizeResourcePath } from "../format/resourceLocation";
import { MINECRAFT_VERSION_PROFILES } from "../format/minecraftVersionProfiles";
import type { GeneratedResource } from "./generatedResource";
import { createDefaultPlayerBehavior, type EmoteMetadata, type EmotePlayerBehavior, type SequenceStep } from "./emoteDefinition";
import type { ImportedProject, ImportedSkinPart, InputFormat } from "./conversionSeed";

export const DEFAULT_TARGET_MINECRAFT_VERSION = "26.4";

export interface SkinCandidate {
  nodeId: string;
  groupId: string;
  sceneId: string;
  attachmentId: string;
  originalAttachment: AttachmentIR;
  fittingOperation?: TransformOperationIR;
  order?: number;
}

export interface ConversionAnimation extends Omit<AnimationIR, "nodes" | "animation" | "target_minecraft_version"> {
  type: "animation";
  clip: ClipIR;
  nodeIds: string[];
  sourceName: string;
  sourceReferenceId?: string;
  sourcePlayback: ClipIR["playback"];
  playbackMode: "source" | NonNullable<NonNullable<ClipIR["playback"]>["mode"]>;
}

export type ConversionSequence = Pick<ConversionAnimation, "id" | "metadata" | "callbacks" | "sourceName"> & {
  type: "sequence";
  settings: { cooldown: string; player: EmotePlayerBehavior };
  steps: SequenceStep[];
};
export type ConversionEntry = ConversionAnimation | ConversionSequence;

export interface ConversionDocument {
  origin: { source: InputFormat; sourceName: string; formatLabel: string; metadata: EmoteMetadata; namespace: string };
  entries: ConversionEntry[];
  nodes: Record<string, NodeIR>;
  targetMinecraftVersion: string;
  skinCandidates: Record<string, SkinCandidate>;
  diagnostics: ConversionIssue[];
  resources: Map<string, GeneratedResource>;
}

export type ImportedConversionDocument = Omit<ConversionDocument, "targetMinecraftVersion"> & { targetMinecraftVersion?: string };

export function animationEntries(document: Pick<ConversionDocument, "entries">): ConversionAnimation[] {
  return document.entries.filter((entry) => entry.type === "animation");
}

export function createConversionDocument(project: ImportedProject, formatLabel: string): ConversionDocument {
  const nodes: Record<string, NodeIR> = {};
  const skinCandidates: Record<string, SkinCandidate> = {};
  const suggestions: Record<string, ImportedSkinPart> = {};
  const nodeVariants = new Map<string, string[]>();
  const reservedNodeIds = new Set(project.animations.flatMap((animation) => Object.keys(animation.ir.nodes)));
  const additionalMetadata = Object.fromEntries(Object.entries(project.suggestedMetadata).filter(([key]) => key !== "name" && key !== "description"));
  const namespace = project.suggestedNamespace ?? "emote";
  const entries = project.animations.map((animation): ConversionAnimation => {
    const ir = structuredClone(animation.ir);
    if (project.source !== "emote_json") ir.id = `${sanitizeNamespace(namespace)}:${sanitizeResourcePath(animation.id)}`;
    if (project.source !== "emote_json") {
      ir.metadata = animation.suggestedMetadata ?? {
        ...additionalMetadata, name: animation.name, description: `${animation.name} emote.`,
      };
    }
    ir.settings = {
      standalone: true,
      cooldown: "0t",
      rotation_deadzone: project.suggestedRotationDeadzone ?? 50,
      player: createDefaultPlayerBehavior(), ...ir.settings,
    };
    Reflect.deleteProperty(ir.settings, "display_interpolation_ticks");
    ir.animation.events = {
      start: ir.animation.events?.start ?? [],
      timeline: ir.animation.events?.timeline ?? [],
      loop: ir.animation.events?.loop ?? [],
      stop: ir.animation.events?.stop ?? [],
    };
    normalizeAnimationTimes(ir.animation, project.source !== "emote_json");
    const documentNodeIds = new Map<string, string>();
    for (const sourceId of orderedNodeIds(ir.nodes)) {
      const sourceNode = ir.nodes[sourceId];
      const importedNodeId = typeof sourceNode.source?.editor_node_id === "string" ? sourceNode.source.editor_node_id : sourceId;
      const node = structuredClone(sourceNode);
      if (node.parent) node.parent = documentNodeIds.get(node.parent)!;
      if (node.source && Object.hasOwn(node.source, "editor_node_id")) {
        delete node.source.editor_node_id;
        node.source.node_id ??= project.nodeHints[importedNodeId]?.sourceNodeId ?? importedNodeId;
      }
      let id = nodeVariants.get(sourceId)?.find((candidate) => JSON.stringify(nodes[candidate]) === JSON.stringify(node));
      if (!id) {
        id = sourceId;
        let suffix = 2;
        while (nodes[id] || (id !== sourceId && reservedNodeIds.has(id))) id = `${sourceId}_${suffix++}`;
        nodes[id] = node;
        nodeVariants.set(sourceId, [...(nodeVariants.get(sourceId) ?? []), id]);
        for (const [attachmentId, candidate] of Object.entries(project.nodeHints[importedNodeId]?.skinCandidates ?? {})) {
          if (node.attachments?.[attachmentId]?.type !== "item_display" && node.attachments?.[attachmentId]?.type !== "player_skin") continue;
          let operationId = "skin_conversion";
          let operationSuffix = 2;
          while (node.transform?.some((operation) => operation.id === operationId)) operationId = `skin_conversion_${operationSuffix++}`;
          const candidateId = attachmentTargetId(id, attachmentId);
          skinCandidates[candidateId] = {
            nodeId: id, groupId: candidate.groupId, sceneId: candidate.sceneId ?? "input", attachmentId,
            originalAttachment: structuredClone(node.attachments[attachmentId]),
            ...(candidate.fittingMatrix ? { fittingOperation: { id: operationId, op: "matrix", value: candidate.fittingMatrix } } : {}),
          };
          const suggested = candidate.suggestion;
          if (suggested) {
            suggestions[candidateId] = suggested;
            skinCandidates[candidateId].order = suggested.order;
          }
        }
      }
      documentNodeIds.set(sourceId, id);
    }
    const { nodes: _nodes, animation: sourceClip, target_minecraft_version: _version, ...fields } = ir;
    const clip = remapClip(sourceClip, (id) => documentNodeIds.get(id) ?? id);
    return {
      ...fields, type: "animation", clip, nodeIds: [...documentNodeIds.values()],
      sourceName: animation.name, sourcePlayback: sourceClip.playback, playbackMode: "source",
      sourceReferenceId: animation.sourceReferenceId,
    };
  });
  let document: ConversionDocument = {
    origin: { source: project.source, sourceName: project.sourceName, formatLabel, metadata: project.suggestedMetadata, namespace },
    targetMinecraftVersion: project.suggestedMinecraftVersion && Object.hasOwn(MINECRAFT_VERSION_PROFILES, project.suggestedMinecraftVersion)
      ? project.suggestedMinecraftVersion : DEFAULT_TARGET_MINECRAFT_VERSION,
    nodes, skinCandidates, entries,
    diagnostics: project.diagnostics, resources: project.resources,
  };
  for (const scene of new Set(Object.values(skinCandidates).map((candidate) => candidate.sceneId))) {
    for (const part of [...new Set(Object.values(suggestions).map((suggestion) => suggestion.part))]) {
      const groups = new Map(Object.entries(suggestions)
        .filter(([id, suggestion]) => suggestion.part === part && skinCandidates[id].sceneId === scene)
        .map(([id, suggestion]) => [skinCandidates[id].groupId, suggestion.order]));
      document = applySkinGroups(document, part, groups, scene);
    }
  }
  return document;
}

export function skinPartAssignments(document: ConversionDocument): Record<string, PlayerSkinPart | null> {
  return Object.fromEntries(Object.entries(document.skinCandidates).map(([id, candidate]) => {
    const attachment = document.nodes[candidate.nodeId].attachments?.[candidate.attachmentId];
    return [id, attachment?.type === "player_skin" ? attachment.part : null];
  }));
}

export function skinPartOrders(document: ConversionDocument): Record<string, number | null> {
  return Object.fromEntries(Object.entries(document.skinCandidates).map(([id, candidate]) => {
    const attachment = document.nodes[candidate.nodeId].attachments?.[candidate.attachmentId];
    if (attachment?.type !== "player_skin") return [id, null];
    return [id, candidate.order ?? orderedSkinGroups(document, attachment.part, candidate.sceneId).get(candidate.groupId)!];
  }));
}

export function assignSkinPart(document: ConversionDocument, selectedCandidateIds: ReadonlySet<string>, part: PlayerSkinPart | null): ConversionDocument {
  const selectedGroupIds = new Set([...selectedCandidateIds].flatMap((id) => document.skinCandidates[id] ? [document.skinCandidates[id].groupId] : []));
  if (!selectedGroupIds.size) return document;
  const selectedSceneIds = new Set([...selectedCandidateIds].flatMap((id) => document.skinCandidates[id] ? [document.skinCandidates[id].sceneId] : []));
  const targetOrdersByScene = new Map([...selectedSceneIds].map((sceneId) => [sceneId, part ? orderedSkinGroups(document, part, sceneId) : new Map<string, number>()]));
  const previousParts = new Set<PlayerSkinPart>();
  const nodes = { ...document.nodes };
  for (const candidate of Object.values(document.skinCandidates)) {
    if (!selectedGroupIds.has(candidate.groupId)) continue;
    const node = nodes[candidate.nodeId];
    const attachment = node.attachments?.[candidate.attachmentId];
    if (attachment?.type !== "player_skin") continue;
    previousParts.add(attachment.part);
    const restored = structuredClone(candidate.originalAttachment);
    if (attachment.visible === undefined) delete restored.visible;
    else restored.visible = attachment.visible;
    if (attachment.entity_snbt === undefined) delete restored.entity_snbt;
    else restored.entity_snbt = attachment.entity_snbt;
    nodes[candidate.nodeId] = { ...node, attachments: { ...node.attachments, [candidate.attachmentId]: restored } };
  }
  let result = { ...document, nodes };
  for (const sceneId of selectedSceneIds) {
    for (const previous of previousParts) result = applySkinGroups(result, previous, orderedSkinGroups(result, previous, sceneId), sceneId);
    const sceneGroupIds = [...selectedGroupIds].filter((group) => Object.values(document.skinCandidates).some((candidate) => candidate.sceneId === sceneId && candidate.groupId === group));
    if (part) {
      const groupOrders = targetOrdersByScene.get(sceneId)!;
      const nextOrder = selectedGroupIds.size === 1 ? [...groupOrders.keys()].filter((group) => !selectedGroupIds.has(group)).length + 1 : null;
      for (const group of sceneGroupIds) {
        const previousOrder = Object.values(document.skinCandidates).find((candidate) => candidate.sceneId === sceneId && candidate.groupId === group)?.order;
        groupOrders.set(group, nextOrder ?? previousOrder ?? 0);
      }
      result = applySkinGroups(result, part, groupOrders, sceneId);
    }
  }
  return result;
}

export function assignSkinOrder(document: ConversionDocument, selectedCandidateIds: ReadonlySet<string>, order: number): ConversionDocument {
  const selectedGroupIds = new Set([...selectedCandidateIds].flatMap((id) => document.skinCandidates[id] ? [document.skinCandidates[id].groupId] : []));
  const selectedSceneIds = new Set([...selectedCandidateIds].flatMap((id) => document.skinCandidates[id] ? [document.skinCandidates[id].sceneId] : []));
  let result = document;
  for (const sceneId of selectedSceneIds) {
    for (const part of [...new Set(Object.values(skinPartAssignments(document)).filter((part): part is PlayerSkinPart => part !== null))]) {
      const groupOrders = orderedSkinGroups(document, part, sceneId);
      if (![...groupOrders.keys()].some((id) => selectedGroupIds.has(id))) continue;
      for (const id of groupOrders.keys()) {
        if (selectedGroupIds.has(id)) groupOrders.set(id, order);
      }
      result = applySkinGroups(result, part, groupOrders, sceneId);
    }
  }
  return result;
}

function orderedSkinGroups(document: ConversionDocument, part: PlayerSkinPart, sceneId: string): Map<string, number> {
  const skinGroups = Object.values(document.skinCandidates).flatMap((candidate) => {
    if (candidate.sceneId !== sceneId) return [];
    const attachment = document.nodes[candidate.nodeId].attachments?.[candidate.attachmentId];
    return attachment?.type === "player_skin" && attachment.part === part ? [{ id: candidate.groupId, order: candidate.order, from: attachment.region.from }] : [];
  }).sort((first, second) => first.from - second.from);
  const orders = new Map<string, number>();
  for (const group of skinGroups) {
    if (!orders.has(group.id)) orders.set(group.id, group.order ?? orders.size);
  }
  return orders;
}

// Groups with the same order share one region; distinct orders divide the part evenly.
function applySkinGroups(document: ConversionDocument, part: PlayerSkinPart, groupOrders: Map<string, number>, sceneId: string): ConversionDocument {
  const nodes = { ...document.nodes };
  const skinCandidates = { ...document.skinCandidates };
  const distinctOrders = [...new Set(groupOrders.values())].sort((first, second) => first - second);
  for (const [id, candidate] of Object.entries(document.skinCandidates)) {
    if (candidate.sceneId !== sceneId) continue;
    const order = groupOrders.get(candidate.groupId);
    if (order === undefined) continue;
    const regionIndex = distinctOrders.indexOf(order);
    const node = nodes[candidate.nodeId];
    const attachment = node.attachments?.[candidate.attachmentId] ?? candidate.originalAttachment;
    nodes[candidate.nodeId] = {
      ...node,
      attachments: {
        ...node.attachments,
        [candidate.attachmentId]: {
          type: "player_skin", part, region: { from: regionIndex / distinctOrders.length, to: (regionIndex + 1) / distinctOrders.length },
          ...(attachment.visible === undefined ? {} : { visible: attachment.visible }),
          ...(attachment.entity_snbt === undefined ? {} : { entity_snbt: attachment.entity_snbt }),
        },
      },
    };
    skinCandidates[id] = { ...candidate, order };
  }
  return { ...document, nodes, skinCandidates };
}

export function replaceEntry(document: ConversionDocument, index: number, entry: ConversionEntry): ConversionDocument {
  if (document.entries[index]?.type !== entry.type) return document;
  const entries = [...document.entries];
  entries[index] = entry;
  return { ...document, entries };
}
