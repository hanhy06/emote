import { parseAnimationDuration, sourceSecondsTime } from "../../format/time";
import { importedNodeHints } from "../../domain/conversionSeed";
import type { AnimationIR, CurveIR, TrackIR, Vector3IR } from "../../domain/animationIR";
import type { ImportedNode, ImportedProject } from "../../domain/conversionSeed";
import { sanitizeResourcePath } from "../../format/resourceLocation";
import { writeDisplayNbt } from "../../format/minecraftData";
import { minecraftVersionProfile } from "../../format/minecraftVersionProfiles";
import type { BdDatapackSource, BdSourceDisplay } from "./bdDatapackSource";
import { ConversionError, skippedAnimationIssue, type ConversionIssue } from "../../foundation/diagnostics";
import { initialDisplayNbt } from "../common/runtimeOutput";
import { importedNodeIR } from "../common/blockbenchAnimationIR";
import { decomposeDisplayMatrix, interpolateDisplayTransformation, type DisplayTransformation } from "./displayTransformation";

export function importBdDatapack(source: BdDatapackSource, sourceName: string): ImportedProject {
  const name = prettify(source.namespace);
  const nodes = Object.fromEntries(source.displays.map((display) => [display.id, importNode(display)]));
  const skipped: ConversionIssue[] = [];
  const animations = source.animations.flatMap((animation) => {
    try {
      parseAnimationDuration(`${animation.durationTicks}t`);
    } catch (reason) {
      skipped.push(skippedAnimationIssue(animation.name, `data/${source.namespace}/function/k/${animation.name}`, reason));
      return [];
    }
    return [{ id: sanitizeResourcePath(animation.name, "default"), name: prettify(animation.name), ir: createBdAnimationIR(animation, nodes, source.displays) }];
  });
  if (animations.length === 0) throw new ConversionError("no_importable_animations", skipped.map((issue) => issue.message).join(" "));
  return {
    source: "bd_datapack",
    sourceName,
    suggestedMetadata: { name, description: `${name} emote.` },
    suggestedNamespace: source.namespace,
    nodeHints: importedNodeHints(nodes),
    animations,
    diagnostics: [...source.diagnostics, ...skipped, ...source.displays.filter((display) => display.type === "anchor").map((display) => ({ severity: "warning" as const, code: "bd_datapack_logical_node", message: `${display.tag} is preserved as a logical node; geometry is unavailable.` })), ...(source.droppedCamera ? [{
      severity: "warning",
      code: "bd_datapack_camera_ignored",
      message: "BD Engine camera movement is not part of the emote format and was ignored.",
      sourcePath: "data/*/function/k/*/keyframe_*.mcfunction",
    } as const] : [])],
    resources: new Map(),
  };
}

function importNode(display: BdSourceDisplay): ImportedNode {
  if (display.type === "anchor") return { binding: { sourceNodeId: display.id }, type: "anchor" };
  const common = {
    binding: { sourceNodeId: display.id, skinGroupId: display.id },
    visible: true,
    ...(display.entitySnbt ? { entitySnbt: display.entitySnbt } : {}),
  };
  if (display.type === "item_display") {
    return { ...common, type: "item_display", itemStack: display.itemStack, displayContext: display.displayContext };
  }
  if (display.type === "block_display") return { ...common, type: "block_display", blockState: display.blockState };
  return { ...common, type: "text_display", text: display.text };
}

function createBdAnimationIR(animation: BdDatapackSource["animations"][number], imported: Record<string, ImportedNode>, displays: readonly BdSourceDisplay[]): AnimationIR {
  const profile = minecraftVersionProfile("26.3");
  const name = prettify(animation.name);
  const nodes: AnimationIR["nodes"] = {};
  const tracks: TrackIR[] = [];

  for (const [id, node] of Object.entries(imported)) {
    const sourceTransforms = animation.transforms[id];
    const display = displays.find((display) => display.id === id)!;
    const interpolated = sourceTransforms.some((frame) => frame.interpolation.type === "linear");
    const initial = interpolated ? decomposeDisplayMatrix(display.defaultMatrix) : undefined;
    nodes[id] = {
      ...importedNodeIR(node),
      visible: node.type === "anchor" ? true : node.visible,
      inherit: { visibility: false },
      source: { node_id: display.tag, editor_node_id: id, nbt: [
        { time: "0t", snbt: display.originalSnbt },
        ...animation.nbt[id].map((frame) => ({ time: `${frame.tick}t`, snbt: writeDisplayNbt(frame.value, profile) })),
      ] },
      transform: initial ? [
        { id: "position", op: "translate", value: initial.position as Vector3IR },
        { id: "left_rotation", op: "rotate_quaternion", value: initial.left_rotation as [number, number, number, number] },
        { id: "scale", op: "scale", value: initial.scale as Vector3IR },
        { id: "right_rotation", op: "rotate_quaternion", value: initial.right_rotation as [number, number, number, number] },
      ] : [{ id: "matrix", op: "matrix", value: display.defaultMatrix }],
    };

    if (sourceTransforms.length && !initial) {
      tracks.push({
        target: { node: id, operation: "matrix" }, channel: "value",
        driver: {
          type: "curve", before: "base", keys: sourceTransforms.map((frame) => ({ time: `${frame.tick}t`, value: frame.matrix })),
          segments: sourceTransforms.slice(1).map(() => ({ interpolation: "step" })),
        },
      });
    }
    if (initial) {
      // Keep interpolation boundaries before emitting separate position, rotation, and scale curves.
      const transformKeys: { timeSeconds: number; pre: DisplayTransformation; post: DisplayTransformation; interpolation: "linear" | "step" }[] = [
        { timeSeconds: 0, pre: initial, post: initial, interpolation: "step" },
      ];
      const putFrame = (timeSeconds: number, pre: DisplayTransformation, post: DisplayTransformation, interpolation: "linear" | "step") => {
        if (timeSeconds > animation.durationTicks / 20) return;
        const previous = transformKeys.at(-1)!;
        if (previous.timeSeconds === timeSeconds) {
          previous.post = post;
          previous.interpolation = interpolation;
        } else transformKeys.push({ timeSeconds, pre, post, interpolation });
      };
      let interpolationState = {
        from: initial, to: initial,
        startSeconds: (display.interpolationDelayTicks ?? 0) / 20,
        durationSeconds: (display.interpolationDurationTicks ?? 0) / 20,
      };
      const sampleTransformation = (timeSeconds: number) => interpolationState.durationSeconds === 0 ? interpolationState.to
        : interpolateDisplayTransformation(interpolationState.from, interpolationState.to,
          (timeSeconds - interpolationState.startSeconds) / interpolationState.durationSeconds);
      for (const frame of sourceTransforms) {
        const animationTimeSeconds = frame.tick / 20;
        const current = sampleTransformation(animationTimeSeconds);
        const interpolationEndSeconds = interpolationState.startSeconds + interpolationState.durationSeconds;
        if (interpolationState.startSeconds > transformKeys.at(-1)!.timeSeconds && interpolationState.startSeconds < animationTimeSeconds) {
          putFrame(interpolationState.startSeconds, interpolationState.from, interpolationState.from, "linear");
        }
        if (interpolationState.durationSeconds > 0 && interpolationEndSeconds > transformKeys.at(-1)!.timeSeconds && interpolationEndSeconds < animationTimeSeconds) {
          putFrame(interpolationEndSeconds, interpolationState.to, interpolationState.to, "step");
        }
        const target = decomposeDisplayMatrix(frame.matrix);
        const durationSeconds = frame.interpolation.type === "step" ? 0 : frame.interpolation.durationTicks / 20;
        const startSeconds = frame.interpolationDelayTicks === undefined ? interpolationState.startSeconds : animationTimeSeconds + frame.interpolationDelayTicks / 20;
        interpolationState = { from: current, to: target, startSeconds, durationSeconds };
        putFrame(animationTimeSeconds, current, sampleTransformation(animationTimeSeconds),
          durationSeconds > 0 && animationTimeSeconds >= startSeconds && animationTimeSeconds < startSeconds + durationSeconds ? "linear" : "step");
      }
      const interpolationEndSeconds = interpolationState.startSeconds + interpolationState.durationSeconds;
      if (interpolationState.startSeconds > transformKeys.at(-1)!.timeSeconds) {
        putFrame(interpolationState.startSeconds, interpolationState.from, interpolationState.from, "linear");
      }
      if (interpolationState.durationSeconds > 0 && interpolationEndSeconds > transformKeys.at(-1)!.timeSeconds) {
        putFrame(interpolationEndSeconds, interpolationState.to, interpolationState.to, "step");
      }
      const animationDurationSeconds = animation.durationTicks / 20;
      if (transformKeys.at(-1)!.timeSeconds < animationDurationSeconds) {
        putFrame(animationDurationSeconds, sampleTransformation(animationDurationSeconds), sampleTransformation(animationDurationSeconds), "step");
      }
      for (const channel of ["position", "left_rotation", "scale", "right_rotation"] as const) {
        const driver: CurveIR = { type: "curve", before: "base",
          keys: transformKeys.map((frame) => ({ time: sourceSecondsTime(frame.timeSeconds), pre: frame.pre[channel], post: frame.post[channel] })),
          segments: transformKeys.slice(0, -1).map((frame) => ({ interpolation: frame.interpolation === "step" ? "step" : channel.endsWith("rotation") ? "slerp" : "linear" })),
        };
        tracks.push({ target: { node: id, operation: channel }, channel: "value", driver });
      }
    }

    const sourceNbt = animation.nbt[id];
    if (sourceNbt.length && node.type !== "anchor") {
      const initialNbt = initialDisplayNbt(node, sourceNbt.map((frame) => frame.value), sourceNbt[0].tick === 0 ? sourceNbt[0].value : undefined);
      const frames = sourceNbt.map((frame) => ({ tick: frame.tick, value: frame.value }));
      const initialFrame = { tick: 0, value: initialNbt };
      if (frames[0].tick === 0) frames[0] = initialFrame;
      else frames.unshift(initialFrame);
      tracks.push({
        target: { node: id, attachment: "display" }, channel: "nbt",
        driver: { type: "state", keys: frames.map((frame) => ({ time: `${frame.tick}t`, value: { merge: writeDisplayNbt(frame.value, profile) } })) },
      });
    }
  }

  return {
    id: `emote:${sanitizeResourcePath(animation.name, "default")}`,
    metadata: { name, description: `${name} emote.` },
    nodes,
    source: { unresolved_commands: structuredClone(animation.unresolvedCommands) },
    animation: { duration: `${animation.durationTicks}t`, playback: { mode: "loop", loop_start: "0t", loop_delay: "0t" }, tracks,
      events: { timeline: animation.unresolvedCommands.map((event) => ({ time: `${event.tick}t`, source: { type: "player" }, origin: { type: "root" }, action: { type: "commands", commands: [event.command.replace(/^\//, "")] } })) },
    },
  };
}

function prettify(value: string): string {
  return value.replaceAll("_", " ").replace(/\b\w/g, (character) => character.toUpperCase());
}
