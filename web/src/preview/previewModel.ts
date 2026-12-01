import type { ConversionAnimation, ConversionDocument } from "../domain/conversionDocument";
import { evaluatePose } from "../domain/animationIRPose";
import { matrix4ToRowMajor } from "../format/matrix";
import { TICKS_PER_SECOND } from "../format/time";
import { PreviewMolangEvaluator } from "./molangEvaluator";
import type { ScalarEvaluatorIR } from "../domain/animationIRCurves";
import type { SelectedFrame } from "../workspace";

export interface PreviewPart {
  candidateId: string;
  matrix: readonly number[];
  conversionMatrix?: readonly number[];
}

export type PreviewAvailability =
  | { status: "full" }
  | { status: "approximate"; reason: string }
  | { status: "unavailable"; reason: string };

export interface PreviewModel {
  availability: PreviewAvailability;
  candidateParts: { candidateId: string; partIndex: number }[];
  parts: PreviewPart[];
}

// Approximation changes preview poses only; authored expressions and export data remain in the document.
export function createPreviewModel(document: ConversionDocument, animation: ConversionAnimation, frame: SelectedFrame): PreviewModel {
  const nodeIds = new Set(animation.nodeIds);
  const candidates = Object.entries(document.skinCandidates).filter(([, candidate]) => nodeIds.has(candidate.nodeId));
  const partIndexesByGroup = new Map<string, number>();
  const candidateParts = candidates.map(([candidateId, candidate]) => {
    if (!partIndexesByGroup.has(candidate.groupId)) partIndexesByGroup.set(candidate.groupId, partIndexesByGroup.size);
    return { candidateId, partIndex: partIndexesByGroup.get(candidate.groupId)! };
  });
  const approximationReasons = new Set<string>();
  const approximate = (reason: string) => { approximationReasons.add(reason); };
  const evaluator = new PreviewMolangEvaluator();
  const evaluate: ScalarEvaluatorIR = (value, progress, base = 0, resolveValue): number => {
    try {
      return evaluator.evaluate(typeof value === "number" ? value : value.molang, {
        animationTimeSeconds, keyframeLerpTime: progress, lifeTimeSeconds: animationTimeSeconds, resolveValue,
      });
    } catch (reason) {
      approximate(reason instanceof Error ? reason.message : String(reason));
      return base;
    }
  };
  const animationTimeSeconds = frame.type === "timeline" ? frame.animationTick / TICKS_PER_SECOND : 0;
  const parts: PreviewPart[] = [];
  let availability: PreviewAvailability = { status: "full" };
  if (animation.clip.clock?.type === "molang") approximate("Runtime animation clock is approximated with elapsed time.");
  if (animation.clip.molang?.initialize || animation.clip.molang?.tick) approximate("Runtime Molang is preserved; dependent expressions use their base components.");
  try {
    const poses = evaluatePose({
      ...animation,
      nodes: Object.fromEntries(animation.nodeIds.map((id) => [id, document.nodes[id]])),
      animation: frame.type === "create" ? { ...animation.clip, tracks: [] } : animation.clip,
    }, animationTimeSeconds, evaluate, approximate);
    for (const [candidateId, candidate] of candidates) {
      const pose = poses[candidate.nodeId];
      if (!pose?.attachments[candidate.attachmentId]) continue;
      parts.push({
        candidateId, matrix: matrix4ToRowMajor(pose.matrix, candidateId),
        ...(candidate.fittingOperation ? { conversionMatrix: candidate.fittingOperation.value } : {}),
      });
    }
    if (approximationReasons.size) availability = { status: "approximate", reason: [...approximationReasons].join(" ") };
  } catch (reason) {
    availability = { status: "unavailable", reason: reason instanceof Error ? reason.message : String(reason) };
  }
  return { availability, candidateParts, parts };
}
