import { Matrix4 } from "three";
import type { ImportedNode } from "../../domain/conversionSeed";
import { itemModelResourcePath, type GeneratedResource } from "../../domain/generatedResource";
import { composeDegreesTransform, matrix4ToRowMajor } from "../../format/matrix";
import { sanitizeNamespace, sanitizeResourcePath } from "../../format/resourceLocation";
import { serializeSnbtString } from "../../format/snbt";
import { ConversionError } from "../../foundation/diagnostics";
import type { BoneEntry } from "../common/blockbenchCubeModel";
import type { BbTexture } from "../common/blockbenchCubeSchema";
import { cubePlayerHeadMatrix, isHiddenAccessoryBone, prepareCubeModels } from "../common/blockbenchCubeSkin";
import { uniqueCubeNodeId, writeCubeResources } from "../common/blockbenchCubeResources";
import type { AjProject, AjProjectCube, AjProjectLocator, ProjectTransformGraph } from "./animatedJavaProjectSchema";
import type { ConversionIssue } from "../../foundation/diagnostics";

export interface AnimatedJavaCubes {
  namespace: string;
  projectPath: string;
  textures: BbTexture[];
  bones: BoneEntry[];
  nodes: Record<string, ImportedNode>;
  nodeIdsBySourceUuid: ReadonlyMap<string, readonly string[]>;
  resources: Map<string, GeneratedResource>;
  diagnostics: ConversionIssue[];
}

export function importAnimatedJavaCubes(project: AjProject, sourceStem: string, graph: ProjectTransformGraph): AnimatedJavaCubes | undefined {
  const elements = project.elements.filter((element): element is AjProjectCube | (AjProjectLocator & { type: "locator" }) => element.type === "cube" || element.type === "locator");
  if (elements.length === 0 && graph.groups.size === 0) return undefined;
  const namespace = sanitizeNamespace(sourceStem, "animated_java");
  const projectPath = sanitizeResourcePath(project.name?.trim() || sourceStem, "model");
  const bones: BoneEntry[] = [];
  const bonesByUuid = new Map<string, BoneEntry>();
  const usedNodeIds = new Set(["scene", ...[...graph.groups.keys()].map((uuid) => `group:${uuid}`),
    ...project.elements.filter((element) => element.type !== "cube" && element.type !== "locator").map((element) => element.uuid)]);
  for (const [uuid, group] of graph.groups) {
    const base = sanitizeResourcePath(group.name, "bone").replaceAll("/", "_");
    let id = base;
    for (let suffix = 2; usedNodeIds.has(id); suffix++) id = `${base}_${suffix}`;
    usedNodeIds.add(id);
    const parentId = graph.groupParents.get(uuid);
    const bone: BoneEntry = { id, uuid, group, parent: parentId ? bonesByUuid.get(parentId) : undefined, cubes: [], locators: [], nodes: [] };
    bones.push(bone);
    bonesByUuid.set(uuid, bone);
  }
  const elementsByUuid = new Map(elements.map((element) => [element.uuid, element]));
  for (const [uuid, parentId] of graph.elementParents) {
    const element = elementsByUuid.get(uuid);
    if (!element) continue;
    const bone = parentId ? bonesByUuid.get(parentId) : undefined;
    if (!bone) throw new ConversionError("invalid_animated_java_cube", `Animated Java ${element.name} is not parented to a group.`, `elements.${element.uuid}`);
    if (element.type === "locator") bone.locators.push(element);
    else bone.cubes.push(element);
  }
  const textures: BbTexture[] = project.textures.map((texture) => ({ ...texture,
    frame_order_type: ["loop", "backwards", "back_and_forth", "custom"].includes(texture.frame_order_type ?? "") ? texture.frame_order_type as BbTexture["frame_order_type"] : undefined,
  }));
  const resources = new Map<string, GeneratedResource>();
  const { playableCubesByBone, skinAssignments, sourceIds, skinSceneIds, diagnostics } = prepareCubeModels(bones);
  const nodes: Record<string, ImportedNode> = {};
  const nodeIdsBySourceUuid = new Map<string, string[]>();
  const bindNode = (source: string, id: string) => nodeIdsBySourceUuid.set(source, [...(nodeIdsBySourceUuid.get(source) ?? []), id]);
  for (const bone of bones) {
    const cubes = playableCubesByBone.get(bone.uuid) ?? [];
    if (cubes.length === 0) {
      nodes[bone.id] = { binding: { sourceNodeId: bone.uuid }, type: "anchor" };
      bone.nodes.push({ id: bone.id, localMatrix: new Matrix4() });
      bindNode(bone.uuid, bone.id);
    }
    for (const [index, cube] of cubes.entries()) {
      const id = index === 0 ? bone.id : uniqueCubeNodeId(bone, cube, index, usedNodeIds);
      const inflate = cube.inflate ?? 0;
      const boneLocalBoundsPixels = {
        from: cube.from.map((value, axis) => value - bone.group.origin[axis] - inflate),
        to: cube.to.map((value, axis) => value - bone.group.origin[axis] + inflate),
      };
      const hiddenAccessory = isHiddenAccessoryBone(bone);
      let skinFittingMatrix = hiddenAccessory ? undefined : cubePlayerHeadMatrix(cube, bone, boneLocalBoundsPixels);
      if (!hiddenAccessory && !skinFittingMatrix) throw new ConversionError("invalid_animated_java_cube", `Cube ${cube.name ?? cube.uuid} cannot be fitted to a player head.`, cube.uuid);
      const rotation = cube.rotation ?? [0, 0, 0];
      const localPivotBlocks = (cube.origin ?? bone.group.origin).map((value, axis) => (value - bone.group.origin[axis]) / 16);
      const cubeLocalMatrix = rotation.every((value) => Math.abs(value) <= 1e-7) ? new Matrix4()
        : composeDegreesTransform(localPivotBlocks, rotation, [1, 1, 1])
          .multiply(new Matrix4().makeTranslation(-localPivotBlocks[0], -localPivotBlocks[1], -localPivotBlocks[2]));
      bone.nodes.push({ id, localMatrix: cubeLocalMatrix });
      const modelPath = `${projectPath}/${id}`;
      const modelGeometry = writeCubeResources(cube, bone.group.origin, project.resolution, textures, namespace, modelPath, resources);
      if (modelGeometry && skinFittingMatrix) {
        skinFittingMatrix = matrix4ToRowMajor(
          modelGeometry.clone().invert().multiply(new Matrix4().fromArray(skinFittingMatrix).transpose()),
          `Cube ${cube.uuid} skin fitting`,
        );
      }
      const skin = hiddenAccessory ? undefined : skinAssignments.get(cube);
      nodes[id] = {
        binding: { sourceNodeId: sourceIds.get(cube)!, skinSceneId: skinSceneIds.get(bone.uuid)!, ...(skin ? { skinGroupId: `${skinSceneIds.get(bone.uuid)}:${skin.part}_${skin.order}` } : {}) },
        type: "item_display",
        visible: true, displayContext: "none",
        itemStack: { id: "minecraft:paper", count: 1, components: [{ name: "minecraft:item_model", value: serializeSnbtString(`${namespace}:${modelPath}`) }] },
        ...(skinFittingMatrix ? { playerHeadConversionMatrix: skinFittingMatrix } : {}), ...(skin ? { suggestedSkin: skin } : {}),
        ...(modelGeometry ? { modelGeometryMatrix: matrix4ToRowMajor(modelGeometry, `Cube ${cube.uuid} model geometry`) } : {}),
      };
      bindNode(bone.uuid, id);
      bindNode(sourceIds.get(cube)!, id);
    }
    for (const [index, locator] of bone.locators.entries()) {
      const name = sanitizeResourcePath(locator.name.trim() || `locator_${index + 1}`, `locator_${index + 1}`).replaceAll("/", "_");
      const base = `${bone.id}_${name}`;
      let id = base;
      for (let suffix = 2; usedNodeIds.has(id); suffix++) id = `${base}_${suffix}`;
      usedNodeIds.add(id);
      const locatorMatrix = composeDegreesTransform(locator.position.map((value, axis) => (value - bone.group.origin[axis]) / 16), locator.rotation, [1, 1, 1]);
      bone.nodes.push({ id, localMatrix: locatorMatrix, ignoreInheritedScale: locator.ignore_inherited_scale, locatorName: locator.name });
      nodes[id] = { binding: { sourceNodeId: locator.uuid }, type: "anchor" };
      bindNode(bone.uuid, id);
      bindNode(locator.uuid, id);
    }
  }
  return { namespace, projectPath, textures, bones, nodes, nodeIdsBySourceUuid, resources, diagnostics };
}

export function writeReferencedAnimatedJavaCubeResources(cubes: AnimatedJavaCubes, resolution: AjProject["resolution"], references: ReadonlySet<string>): void {
  const usedNodeIds = new Set(cubes.bones.map((bone) => bone.id));
  for (const bone of cubes.bones) {
    for (const [index, cube] of bone.cubes.entries()) {
      const id = index === 0 ? bone.id : uniqueCubeNodeId(bone, cube, index, usedNodeIds);
      const modelPath = `${cubes.projectPath}/${id}`;
      const path = itemModelResourcePath(cubes.namespace, modelPath);
      if (references.has(path) && !cubes.resources.has(path)) {
        writeCubeResources(cube, bone.group.origin, resolution, cubes.textures, cubes.namespace, modelPath, cubes.resources);
      }
    }
  }
}
