import { parseMinecraftTime } from "../format/time";
import { Euler, Matrix4, Quaternion, Vector3 } from "three";
import { orderedNodeIds, type AnimationIR, type ScalarIR, type TrackIR, type ValueDriverIR, type VisibilityDriverIR, type VisibilityIR } from "./animationIR";
import { sampleCurve, type ScalarEvaluatorIR } from "./animationIRCurves";

export interface NodePoseIR {
  matrix: Matrix4;
  orientation: Quaternion;
  visible: boolean;
  attachments: Record<string, boolean>;
}

// Base-value and matrix-orientation approximations require an explicit callback.
export function evaluatePose(animation: AnimationIR, animationTimeSeconds: number, evaluate: ScalarEvaluatorIR, onApproximation?: (reason: string) => void): Record<string, NodePoseIR> {
  const result: Record<string, NodePoseIR> = {};
  const tracks = new Map(animation.animation.tracks.map((track) => [JSON.stringify([track.target.node, track.target.operation, track.target.attachment, track.channel]), track]));
  const findTrack = (node: string, channel: TrackIR["channel"], operation?: string, attachment?: string) => tracks.get(JSON.stringify([node, operation, attachment, channel]));
  const sharedValues = new Map<string, number[]>();
  const evaluatingValues = new Set<string>();
  const scalar: ScalarEvaluatorIR = (raw, progress, base) => evaluate(raw, progress, base, resolveValue);
  const resolveValue = (id: string, component: number): number => {
    const definition = animation.animation.values?.[id];
    if (!definition) throw new Error(`Unknown shared value ${id}.`);
    if (!Number.isInteger(component) || component < 0 || component >= definition.base.length) throw new Error(`Invalid component for shared value ${id}.`);
    let cached = sharedValues.get(id);
    if (!cached) {
      if (evaluatingValues.has(id)) throw new Error(`Cyclic shared value ${id}.`);
      evaluatingValues.add(id);
      try {
        cached = sampleValue(definition, definition.base, animationTimeSeconds + (definition.time_offset ? parseMinecraftTime(definition.time_offset) / 20 : 0));
        sharedValues.set(id, cached);
      } finally {
        evaluatingValues.delete(id);
      }
    }
    return cached[component];
  };
  const sampleValue = (driver: ValueDriverIR | undefined, base: readonly number[], sampleTimeSeconds = animationTimeSeconds): number[] => {
    if (!driver) return [...base];
    if (driver.type === "curve") return sampleCurve(driver, sampleTimeSeconds, base, scalar);
    if (driver.type !== "expression" || !Array.isArray(driver.value)) throw new Error("Transform requires an expression vector or curve.");
    return driver.value.map((raw: ScalarIR, axis) => scalar(raw, 0, base[axis]));
  };
  const sampleVisibility = (driver: VisibilityDriverIR | undefined, base: boolean): boolean => {
    if (!driver) return base;
    let raw: VisibilityIR;
    if (driver.type === "expression") raw = driver.value;
    else if (driver.type === "state") {
      const key = driver.keys.filter((key) => parseMinecraftTime(key.time) / 20 <= animationTimeSeconds).at(-1);
      if (!key) return base;
      raw = key.value;
    } else throw new Error("Visibility requires an expression or state driver.");
    return typeof raw === "boolean" ? raw : scalar(raw, 0, base ? 1 : 0) !== 0;
  };
  const sampledTracks = new Map<TrackIR, number[] | boolean | Error>();
  for (const track of animation.animation.tracks) {
    const node = animation.nodes[track.target.node];
    if (track.channel === "value") {
      try {
        const base = node.transform!.find((operation) => operation.id === track.target.operation)!.value;
        const weight = track.blend ? scalar(track.blend.weight, 0, 1) : 1;
        const sample = sampleValue(track.driver, base);
        sampledTracks.set(track, track.blend ? sample.map((axis, index) => track.blend!.base[index] + (axis - track.blend!.base[index]) * weight) : sample);
      } catch (reason) {
        if (!onApproximation) throw reason;
        sampledTracks.set(track, reason instanceof Error ? reason : new Error(String(reason)));
      }
    } else if (track.channel === "visible") {
      const base = track.target.attachment ? node.attachments?.[track.target.attachment]?.visible ?? true : node.visible ?? true;
      sampledTracks.set(track, sampleVisibility(track.driver, base));
    }
  }
  for (const id of orderedNodeIds(animation.nodes)) {
    const node = animation.nodes[id];
    const localMatrix = new Matrix4();
    const rotation = new Quaternion();
    let hasMatrix = false;
    for (const operation of node.transform ?? []) {
      let operationValues: number[];
      try {
        const track = findTrack(id, "value", operation.id);
        const sample = track ? sampledTracks.get(track) : undefined;
        if (sample instanceof Error) throw sample;
        operationValues = sample ? sample as number[] : [...operation.value];
        operationValues = operationValues.map((component, axis) => {
          if (Number.isFinite(component)) return component;
          if (!onApproximation) throw new Error(`${id}.${operation.id}[${axis}] produced a non-finite transform.`);
          onApproximation(`${id}.${operation.id}[${axis}] uses its base component.`);
          return operation.value[axis];
        });
      } catch (reason) {
        if (!onApproximation) throw reason;
        onApproximation(`${id}.${operation.id} uses its base operation.`);
        operationValues = [...operation.value];
      }
      if (operation.op === "translate") localMatrix.multiply(new Matrix4().makeTranslation(operationValues[0], operationValues[1], operationValues[2]));
      else if (operation.op === "scale") localMatrix.multiply(new Matrix4().makeScale(operationValues[0], operationValues[1], operationValues[2]));
      else if (operation.op === "matrix") {
        localMatrix.multiply(new Matrix4().set(...operationValues as Parameters<Matrix4["set"]>));
        hasMatrix = true;
      } else {
        const operationRotation = operation.op === "rotate_euler"
          ? new Quaternion().setFromEuler(new Euler(
            operationValues[0] * Math.PI / 180, operationValues[1] * Math.PI / 180, operationValues[2] * Math.PI / 180, operation.order,
          ))
          : new Quaternion(...operationValues as [number, number, number, number]).normalize();
        localMatrix.multiply(new Matrix4().makeRotationFromQuaternion(operationRotation));
        rotation.multiply(operationRotation);
      }
    }
    let worldMatrix = localMatrix;
    const visibilityTrack = findTrack(id, "visible");
    let effectiveVisible = visibilityTrack ? sampledTracks.get(visibilityTrack) as boolean : node.visible ?? true;
    let orientation = rotation;
    if (node.parent) {
      const parent = result[node.parent];
      if ((node.inherit?.rotation ?? "parent") === "entity" || node.inherit?.scale === false) {
        let ancestor: string | undefined = node.parent;
        while (ancestor) {
          if (animation.nodes[ancestor].transform?.some((operation) => operation.op === "matrix")) {
            if (!onApproximation) throw new Error(`Selective inheritance at ${id} requires explicit ancestor orientation.`);
            onApproximation(`Selective inheritance at ${id} uses a decomposed matrix orientation.`);
          }
          ancestor = animation.nodes[ancestor].parent;
        }
      }
      const parentRotation = new Matrix4().makeRotationFromQuaternion(parent.orientation);
      const inheritRotation = node.inherit?.rotation === "entity" ? new Matrix4() : parentRotation.clone();
      const residual = parentRotation.clone().invert().multiply(parent.matrix.clone().setPosition(0, 0, 0));
      if (node.inherit?.scale !== false) inheritRotation.multiply(residual);
      inheritRotation.setPosition(new Vector3().setFromMatrixPosition(parent.matrix));
      worldMatrix = inheritRotation.multiply(localMatrix);
      orientation = node.inherit?.rotation === "entity" ? rotation : parent.orientation.clone().multiply(rotation);
      if (node.inherit?.visibility !== false) effectiveVisible &&= parent.visible;
    }
    if (hasMatrix && Object.values(animation.nodes).some((child) => child.parent === id && (child.inherit?.scale === false || child.inherit?.rotation === "entity"))) {
      if (!onApproximation) throw new Error(`Matrix node ${id} cannot provide selective inheritance orientation.`);
      worldMatrix.decompose(new Vector3(), orientation, new Vector3());
      onApproximation(`Matrix node ${id} uses a decomposed orientation.`);
    }
    const attachments = Object.fromEntries(Object.entries(node.attachments ?? {}).sort(([a], [b]) => a.localeCompare(b))
      .map(([attachmentId, attachment]) => {
        const track = findTrack(id, "visible", undefined, attachmentId);
        return [attachmentId, effectiveVisible && (track ? sampledTracks.get(track) as boolean : attachment.visible ?? true)];
      }));
    result[id] = { matrix: worldMatrix, orientation, visible: effectiveVisible, attachments };
  }
  return result;
}
