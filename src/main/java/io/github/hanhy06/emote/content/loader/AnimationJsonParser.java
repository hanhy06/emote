package io.github.hanhy06.emote.content.loader;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.github.hanhy06.emote.api.EmoteLoadException;
import io.github.hanhy06.emote.api.EmotePlayerBehavior;
import io.github.hanhy06.emote.api.animation.EmoteAnimation;
import io.github.hanhy06.emote.content.LoadedAnimation;
import io.github.hanhy06.emote.skin.model.PlayerSkinPart;
import io.github.hanhy06.emote.skin.model.PlayerSkinSource;
import io.github.hanhy06.emote.skin.model.SkinOverride;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.TagParser;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;

import java.nio.file.Path;
import java.util.*;

import static io.github.hanhy06.emote.api.animation.EmoteAnimation.*;

public final class AnimationJsonParser {
    private static final Set<String> CONTENT_FIELDS = Set.of("item", "item_display", "block_state", "text");

    public LoadedAnimation parse(Path path) throws EmoteLoadException {
        return parse(EmoteJsonDocument.read(path));
    }

    public LoadedAnimation parse(Path path, byte[] bytes) throws EmoteLoadException {
        return parse(EmoteJsonDocument.parse(path, bytes));
    }

    LoadedAnimation parse(EmoteJsonDocument document) throws EmoteLoadException {
        JsonObject root = document.root();
        if (!document.type().equals("animation")) {
            throw document.error("$.type", "must equal animation");
        }
        document.requireSchemaVersion(root, SCHEMA_VERSION);
        Identifier id = document.requireIdentifier(document.requireString(root, "id", "$"), "$.id");
        Map<String, Node> nodes = nodes(document.requireObject(root, "nodes", "$"), document);
        JsonObject clip = document.requireObject(root, "animation", "$");
        int durationTicks = document.requireTicks(clip, "duration", "$.animation", 1);
        if (durationTicks > 12000) {
            throw document.error("$.animation.duration", "must not exceed 12000 ticks");
        }
        JsonObject playback = object(clip, "playback", "$.animation", document);
        PlaybackMode mode = enumeration(PlaybackMode.class, text(playback, "mode", "once", "$.animation.playback", document), "$.animation.playback.mode", document);
        int loopStartTick = playback.has("loop_start") ? document.requireTicks(playback, "loop_start", "$.animation.playback", 0) : 0;
        if (loopStartTick >= durationTicks || mode != PlaybackMode.LOOP && loopStartTick != 0) throw document.error("$.animation.playback.loop_start", "invalid loop start");
        ScalarValue startDelay = delay(playback, "start_delay", document);
        ScalarValue loopDelay = delay(playback, "loop_delay", document);
        JsonObject settings = object(root, "settings", "$", document);
        int cooldownTicks = settings.has("cooldown") ? document.requireTicks(settings, "cooldown", "$.settings", 0) : 0;
        double deadzone = number(settings, "rotation_deadzone", 50, "$.settings", document);
        if (deadzone < 0 || deadzone > 180) {
            throw document.error("$.settings.rotation_deadzone", "must be between 0 and 180");
        }
        EmotePlayerBehavior playerBehavior = parsePlayerBehavior(object(settings, "player", "$.settings", document), document);
        JsonObject molangObject = object(clip, "molang", "$.animation", document);
        Molang molang = new Molang(molang(molangObject, "initialize", "$.animation.molang", document), molang(molangObject, "tick", "$.animation.molang", document));
        JsonObject clock = object(clip, "clock", "$.animation", document);
        String clockType = text(clock, "type", "elapsed", "$.animation.clock", document);
        if (!Set.of("elapsed", "molang").contains(clockType)) {
            throw document.error("$.animation.clock.type", "unknown clock");
        }
        String expression = clockType.equals("molang") ? molang(clock, "expression", "$.animation.clock", document) : null;
        if (clockType.equals("molang") && expression == null) throw document.error("$.animation.clock.expression", "is required");
        List<Track> tracks = tracks(
            document.requireArray(clip, "tracks", "$.animation"), nodes, durationTicks, document
        );
        Events events = events(
            object(clip, "events", "$.animation", document), nodes, durationTicks, document
        );
        return new LoadedAnimation(document.sourcePath(), new EmoteAnimation(id,
            document.metadata(),
            new Settings(bool(settings, "standalone", true, "$.settings", document), cooldownTicks, (float) deadzone, playerBehavior,
                new PlaybackSettings(mode, loopStartTick, startDelay, loopDelay)),
            molang, nodes, new Clip(durationTicks, tracks, events, expression, sharedValues(object(clip, "values", "$.animation", document), durationTicks, document)), document.callbacks(),
            root.has("target_minecraft_version") ? document.requireString(root, "target_minecraft_version", "$") : null,
            object(root, "resources", "$", document), object(root, "source", "$", document), skin(root, document)));
    }

    private Skin skin(JsonObject root, EmoteJsonDocument document) throws EmoteLoadException {
        JsonObject skin = object(root, "skin", "$", document);
        PlayerSkinSource defaultSource = null;
        if (skin.has("default")) {
            try {
                byte[] png = Base64.getDecoder().decode(document.requireString(skin, "default", "$.skin"));
                PlayerSkinSource.readPng(png);
                defaultSource = PlayerSkinSource.fromPng(png);
            } catch (IllegalArgumentException | java.io.IOException exception) {
                throw document.error("$.skin.default", exception.getMessage());
            }
        }
        SkinOverride override = null;
        if (skin.has("override")) {
            JsonObject overrideObject = document.requireObject(skin, "override", "$.skin");
            String texture = document.requireString(overrideObject, "texture", "$.skin.override");
            String mask = document.requireString(overrideObject, "mask", "$.skin.override");
            try {
                override = new SkinOverride(Base64.getDecoder().decode(texture), Base64.getDecoder().decode(mask));
            } catch (IllegalArgumentException | java.io.IOException exception) {
                throw document.error("$.skin.override", exception.getMessage());
            }
        }
        return new Skin(defaultSource, override);
    }

    private EmotePlayerBehavior parsePlayerBehavior(JsonObject player, EmoteJsonDocument document) throws EmoteLoadException {
        String path = "$.settings.player";
        String stopPath = path + ".stop_conditions";
        JsonObject stopConditions = object(player, "stop_conditions", path, document);
        double distance = number(stopConditions, "movement_distance", 0.3, stopPath, document);
        if (distance < 0) throw document.error(stopPath + ".movement_distance", "must not be negative");
        return new EmotePlayerBehavior(bool(player, "hidden", true, path, document), bool(player, "auto_third_person", true, path, document),
            new EmotePlayerBehavior.StopConditions(distance, bool(stopConditions, "jump", true, stopPath, document), bool(stopConditions, "submerge", true, stopPath, document),
                bool(stopConditions, "ride", true, stopPath, document), bool(stopConditions, "damage", true, stopPath, document),
                bool(stopConditions, "attack", true, stopPath, document), bool(stopConditions, "game_mode_change", true, stopPath, document)));
    }

    private Map<String, Node> nodes(JsonObject input, EmoteJsonDocument document) throws EmoteLoadException {
        Map<String, Node> nodes = new LinkedHashMap<>();
        for (var entry : input.entrySet()) {
            String nodePath = "$.nodes." + entry.getKey();
            if (entry.getKey().isBlank()) throw document.error("$.nodes", "node id must not be blank");
            JsonObject nodeObject = document.requireObject(entry.getValue(), nodePath);
            List<Operation> operations = new ArrayList<>();
            Set<String> operationIds = new HashSet<>();
            JsonArray transforms = document.optionalArray(nodeObject, "transform", nodePath);
            if (transforms != null) {
                for (int index = 0; index < transforms.size(); index++) {
                    String transformPath = nodePath + ".transform[" + index + "]";
                    JsonObject transform = document.requireObject(transforms.get(index), transformPath);
                    String operationId = nonempty(transform, "id", transformPath, document);
                    if (!operationIds.add(operationId)) {
                        throw document.error(transformPath + ".id", "duplicate operation");
                    }
                    OperationType operationType = enumeration(
                        OperationType.class, nonempty(transform, "op", transformPath, document), transformPath + ".op", document
                    );
                    RotationOrder rotationOrder = operationType == OperationType.ROTATE_EULER
                        ? enumeration(RotationOrder.class, nonempty(transform, "order", transformPath, document), transformPath + ".order", document)
                        : null;
                    int componentCount = operationType == OperationType.MATRIX ? 16
                        : operationType == OperationType.ROTATE_QUATERNION ? 4 : 3;
                    List<Double> operationValues = new ArrayList<>();
                    VectorValue vector = vector(
                        document.requireElement(transform, "value", transformPath), componentCount, true, transformPath + ".value", document
                    );
                    for (ScalarValue component : vector.components()) {
                        operationValues.add(((ConstantValue) component).value());
                    }
                    if (componentCount == 4) {
                        double length = Math.sqrt(operationValues.stream().mapToDouble(value -> value * value).sum());
                        if (length == 0 || !Double.isFinite(length)) {
                            throw document.error(transformPath + ".value", "invalid quaternion");
                        }
                        operationValues.replaceAll(value -> value / length);
                    }
                    operations.add(new Operation(operationId, operationType, rotationOrder, operationValues));
                }
            }
            JsonObject inherit = object(nodeObject, "inherit", nodePath, document);
            Inheritance inheritance = new Inheritance(enumeration(RotationInheritance.class, text(inherit, "rotation", "parent", nodePath + ".inherit", document), nodePath + ".inherit.rotation", document),
                bool(inherit, "scale", true, nodePath + ".inherit", document), bool(inherit, "visibility", true, nodePath + ".inherit", document));
            Map<String, Attachment> attachments = new TreeMap<>();
            for (var attachmentEntry : object(nodeObject, "attachments", nodePath, document).entrySet()) {
                if (attachmentEntry.getKey().isBlank()) throw document.error(nodePath + ".attachments", "attachment id must not be blank");
                String attachmentPath = nodePath + ".attachments." + attachmentEntry.getKey();
                JsonObject definition = document.requireObject(attachmentEntry.getValue(), attachmentPath);
                String type = nonempty(definition, "type", attachmentPath, document);
                boolean visible = bool(definition, "visible", true, attachmentPath, document);
                CompoundTag nbt = definition.has("entity_snbt") ? compound(document.requireString(definition, "entity_snbt", attachmentPath), attachmentPath + ".entity_snbt", true, document) : new CompoundTag();
                Attachment attachment = switch (type) {
                    case "item_display" -> new ItemAttachment(visible, nbt, compound(document.requireString(definition, "item_stack_snbt", attachmentPath), attachmentPath + ".item_stack_snbt", false, document), nonempty(definition, "item_display", attachmentPath, document));
                    case "block_display" -> new BlockAttachment(visible, nbt, compound(document.requireString(definition, "block_state_snbt", attachmentPath), attachmentPath + ".block_state_snbt", false, document));
                    case "text_display" -> new TextAttachment(visible, nbt, document.requireElement(definition, "text", attachmentPath));
                    case "player_skin" -> {
                        PlayerSkinPart part = enumeration(PlayerSkinPart.class, nonempty(definition, "part", attachmentPath, document), attachmentPath + ".part", document);
                        JsonObject region = document.requireObject(definition, "region", attachmentPath);
                        double from = number(region, "from", attachmentPath + ".region", document);
                        double to = number(region, "to", attachmentPath + ".region", document);
                        if (!(from >= 0 && from < to && to <= 1)) throw document.error(attachmentPath + ".region", "must satisfy 0 <= from < to <= 1");
                        yield new SkinAttachment(visible, part, from, to);
                    }
                    case "external" -> new ExternalAttachment(visible, document.requireIdentifier(nonempty(definition, "key", attachmentPath, document), attachmentPath + ".key"), document.requireElement(definition, "data", attachmentPath));
                    default -> throw document.error(attachmentPath + ".type", "unknown attachment");
                };
                if (isNonDisplayAttachment(attachment) && definition.has("entity_snbt")) throw document.error(attachmentPath + ".entity_snbt", "requires a display attachment");
                attachments.put(attachmentEntry.getKey(), attachment);
            }
            nodes.put(entry.getKey(), new Node(nodeObject.has("name") ? document.requireString(nodeObject, "name", nodePath) : null,
                nodeObject.has("parent") ? nonempty(nodeObject, "parent", nodePath, document) : null, inheritance, bool(nodeObject, "visible", true, nodePath, document),
                operations, attachments, object(nodeObject, "source", nodePath, document)));
        }
        return nodes;
    }

    private static boolean isNonDisplayAttachment(Attachment attachment) {
        return !(attachment instanceof ItemAttachment || attachment instanceof BlockAttachment || attachment instanceof TextAttachment);
    }

    private List<Track> tracks(
        JsonArray input,
        Map<String, Node> nodes,
        int durationTicks,
        EmoteJsonDocument document
    ) throws EmoteLoadException {
        List<Track> result = new ArrayList<>();
        Set<List<String>> signatures = new HashSet<>();
        for (int i = 0; i < input.size(); i++) {
            String path = "$.animation.tracks[" + i + "]";
            JsonObject raw = document.requireObject(input.get(i), path);
            JsonObject target = document.requireObject(raw, "target", path);
            String nodeId = nonempty(target, "node", path + ".target", document);
            Node node = document.requireNode(nodes, nodeId, path + ".target.node");
            String operationId = target.has("operation") ? nonempty(target, "operation", path + ".target", document) : null;
            String attachmentId = target.has("attachment") ? nonempty(target, "attachment", path + ".target", document) : null;
            if (operationId != null && attachmentId != null) {
                throw document.error(path + ".target", "cannot target operation and attachment together");
            }
            Operation operation = null;
            if (operationId != null) {
                for (Operation candidate : node.transform()) {
                    if (candidate.id().equals(operationId)) operation = candidate;
                }
                if (operation == null) throw document.error(path + ".target.operation", "unknown operation");
            }
            Attachment attachment = attachmentId == null ? null : node.attachments().get(attachmentId);
            if (attachmentId != null && attachment == null) throw document.error(path + ".target.attachment", "unknown attachment");
            Channel channel = enumeration(Channel.class, nonempty(raw, "channel", path, document), path + ".channel", document);
            if (channel == Channel.VALUE && operation == null || channel != Channel.VALUE && operation != null) throw document.error(path + ".target", "channel does not match target");
            if (channel == Channel.NBT && isNonDisplayAttachment(attachment)) throw document.error(path + ".target", "NBT requires a display attachment");
            Target destination = new Target(nodeId, operationId, attachmentId);
            List<String> signature = List.of(nodeId, Objects.toString(operationId, ""), Objects.toString(attachmentId, ""), channel.name());
            if (!signatures.add(signature)) throw document.error(path + ".target", "duplicate target/channel");
            int componentCount = operation == null ? 0 : operation.op() == OperationType.MATRIX ? 16 : operation.op() == OperationType.ROTATE_QUATERNION ? 4 : 3;
            Blend blend = null;
            if (raw.has("blend")) {
                if (channel != Channel.VALUE || componentCount != 3) {
                    throw document.error(path + ".blend", "requires a three-component value track");
                }
                JsonObject blendObject = document.requireObject(raw, "blend", path);
                blend = new Blend(
                    vector(document.requireElement(blendObject, "base", path + ".blend"), componentCount, true, path + ".blend.base", document).components().stream()
                        .map(component -> ((ConstantValue) component).value()).toList(),
                    scalar(document.requireElement(blendObject, "weight", path + ".blend"), path + ".blend.weight", document)
                );
            }
            result.add(new Track(
                destination,
                channel,
                driver(document.requireObject(raw, "driver", path), channel, componentCount, durationTicks, path + ".driver", document),
                blend
            ));
        }
        return result;
    }

    private Map<String, SharedValue> sharedValues(JsonObject input, int durationTicks, EmoteJsonDocument document) throws EmoteLoadException {
        Map<String, SharedValue> result = new LinkedHashMap<>();
        for (var entry : input.entrySet()) {
            String path = "$.animation.values." + entry.getKey();
            if (entry.getKey().isBlank()) throw document.error(path, "value id must not be blank");
            JsonObject raw = document.requireObject(entry.getValue(), path);
            JsonArray base = document.requireArray(raw, "base", path);
            if (base.size() != 1 && base.size() != 3) throw document.error(path + ".base", "must contain one or three components");
            List<Double> components = vector(base, base.size(), true, path + ".base", document).components().stream().map(v -> ((ConstantValue) v).value()).toList();
            int timeOffsetTicks = raw.has("time_offset") ? document.requireTicks(raw, "time_offset", path, 0) : 0;
            result.put(entry.getKey(), new SharedValue(components, driver(raw, Channel.VALUE, base.size(), durationTicks, path, document), timeOffsetTicks));
        }
        return result;
    }

    private Driver driver(JsonObject driver, Channel channel, int componentCount, int durationTicks, String path, EmoteJsonDocument document) throws EmoteLoadException {
        DriverType driverType = enumeration(DriverType.class, nonempty(driver, "type", path, document), path + ".type", document);
        String beforePolicy = text(driver, "before", "base", path, document);
        String keyPolicy = text(driver, "at_key", "post", path, document);
        if (!Set.of("pre", "post", "segment").contains(keyPolicy)) throw document.error(path + ".at_key", "invalid key policy");
        if (keyPolicy.equals("segment") && (driverType != DriverType.CURVE || componentCount != 1 && componentCount != 3)) throw document.error(path + ".at_key", "segment sampling requires a scalar or three-component curve");
        String evaluationOrder = text(driver, "evaluation", "vector", path, document);
        if (!Set.of("vector", "component").contains(evaluationOrder)) throw document.error(path + ".evaluation", "invalid evaluation order");
        if (evaluationOrder.equals("component") && (driverType != DriverType.CURVE || componentCount != 1 && componentCount != 3)) throw document.error(path + ".evaluation", "component evaluation requires a scalar or three-component curve");
        if (!Set.of("base", "first_pre").contains(beforePolicy)) throw document.error(path + ".before", "invalid before policy");
        Value expression = null;
        List<Keyframe> keys = new ArrayList<>();
        List<Segment> segments = new ArrayList<>();
        if (driverType == DriverType.EXPRESSION) {
            if (channel == Channel.NBT) throw document.error(path, "requires a state curve");
            expression = value(document.requireElement(driver, "value", path), channel, componentCount, path + ".value", document);
        } else {
            if (driverType == DriverType.CURVE && channel != Channel.VALUE || driverType == DriverType.STATE && channel == Channel.VALUE) throw document.error(path + ".type", "driver does not match channel");
            JsonArray keysArray = document.requireArray(driver, "keys", path);
            if (keysArray.isEmpty()) throw document.error(path + ".keys", "must not be empty");
            int previousTick = -1;
            for (int index = 0; index < keysArray.size(); index++) {
                String keyPath = path + ".keys[" + index + "]";
                JsonObject keyframe = document.requireObject(keysArray.get(index), keyPath);
                int tick = document.requireTicks(keyframe, "time", keyPath, 0);
                if (driverType == DriverType.STATE && tick > durationTicks || tick < previousTick || tick == previousTick && channel != Channel.NBT) {
                    throw document.error(keyPath + ".time", driverType == DriverType.CURVE ? "must increase strictly and be non-negative" : channel == Channel.NBT ? "must not decrease and must be within duration" : "must increase strictly within duration");
                }
                previousTick = tick;
                Value pre, post;
                if (keyframe.has("value")) {
                    if (keyframe.has("pre") || keyframe.has("post")) throw document.error(keyPath, "value and pre/post are exclusive");
                    pre = post = value(document.requireElement(keyframe, "value", keyPath), channel, componentCount, keyPath + ".value", document);
                } else {
                    if (driverType == DriverType.STATE) throw document.error(keyPath + ".value", "is required");
                    pre = value(document.requireElement(keyframe, "pre", keyPath), channel, componentCount, keyPath + ".pre", document);
                    post = value(document.requireElement(keyframe, "post", keyPath), channel, componentCount, keyPath + ".post", document);
                }
                keys.add(new Keyframe(tick, pre, post));
            }
            if (driverType == DriverType.CURVE) {
                JsonArray arraySegments = document.requireArray(driver, "segments", path);
                if (arraySegments.size() != keys.size() - 1) throw document.error(path + ".segments", "must contain keys.length - 1 segments");
                for (int index = 0; index < arraySegments.size(); index++) {
                    String segmentPath = path + ".segments[" + index + "]";
                    segments.add(segment(document.requireObject(arraySegments.get(index), segmentPath), componentCount, segmentPath, document));
                }
            }
        }
        return new Driver(driverType, expression, keys, segments, beforePolicy.equals("first_pre"), enumeration(KeyPolicy.class, keyPolicy, path + ".at_key", document), evaluationOrder.equals("component"));
    }

    private Segment segment(JsonObject raw, int componentCount, String path, EmoteJsonDocument document) throws EmoteLoadException {
        Interpolation interpolation = enumeration(Interpolation.class, nonempty(raw, "interpolation", path, document), path + ".interpolation", document);
        if (componentCount == 16 && interpolation != Interpolation.STEP || componentCount == 4 && interpolation != Interpolation.STEP && interpolation != Interpolation.SLERP || componentCount != 4 && interpolation == Interpolation.SLERP) throw document.error(path + ".interpolation", "does not match value dimension");
        Easing easing = null;
        if (raw.has("easing")) {
            if (interpolation == Interpolation.STEP) throw document.error(path + ".easing", "not allowed for step");
            JsonObject e = document.requireObject(raw, "easing", path);
            String ep = path + ".easing", kernel = nonempty(e, "kernel", ep, document);
            if (!Set.of("linear", "power", "sine", "expo", "circ", "back", "blockbench_elastic", "blockbench_bounce", "blockbench_expo", "blockbench_steps", "steps").contains(kernel)) throw document.error(ep + ".kernel", "unknown easing");
            String direction = kernel.equals("linear") ? "in" : nonempty(e, "direction", ep, document);
            if (!Set.of("in", "out", "in_out").contains(direction)) throw document.error(ep + ".direction", "invalid easing direction");
            String field = switch (kernel) {
                case "power" -> "exponent";
                case "back" -> "overshoot";
                case "blockbench_elastic" -> "frequency";
                case "blockbench_bounce" -> "bounciness";
                case "steps", "blockbench_steps" -> "count";
                default -> null;
            };
            ScalarValue parameter = field == null ? new ConstantValue(0) : e.has(field) ? scalar(e.get(field), ep + "." + field, document)
                : switch (kernel) {
                    case "back" -> new ConstantValue(1.70158);
                    case "blockbench_elastic" -> new ConstantValue(1);
                    case "blockbench_bounce" -> new ConstantValue(0.5);
                    default -> throw document.error(ep + "." + field, "is required");
                };
            if (parameter instanceof ConstantValue(double value) && (kernel.equals("power") && value <= 0
                || Set.of("steps", "blockbench_steps").contains(kernel) && (value < 2 || value != Math.floor(value)))) throw document.error(ep, "invalid easing parameter");
            if (interpolation == Interpolation.BEZIER && Set.of("back", "blockbench_elastic").contains(kernel)) throw document.error(ep, "overshoot easing is not supported for Bezier");
            easing = new Easing(kernel, direction, parameter);
        }
        List<BezierHandle> handles = new ArrayList<>();
        String controlOrder = text(raw, "control_order", "time_value", path, document);
        if (!Set.of("time_value", "in_out").contains(controlOrder)) throw document.error(path + ".control_order", "invalid control order");
        if (interpolation == Interpolation.BEZIER) {
            JsonArray h = document.requireArray(raw, "handles", path);
            if (h.size() != componentCount) throw document.error(path + ".handles", "must match value dimension");
            for (int i = 0; i < h.size(); i++) {
                String hp = path + ".handles[" + i + "]";
                JsonObject handle = document.requireObject(h.get(i), hp), out = document.requireObject(handle, "out", hp), in = document.requireObject(handle, "in", hp);
                ScalarValue outTime = scalar(document.requireElement(out, "time", hp + ".out"), hp + ".out.time", document), inTime = scalar(document.requireElement(in, "time", hp + ".in"), hp + ".in.time", document);
                String outClamp = text(out, "clamp", "none", hp + ".out", document), inClamp = text(in, "clamp", "none", hp + ".in", document);
                if (!Set.of("none", "rescale_value").contains(outClamp) || !Set.of("none", "rescale_value").contains(inClamp)) throw document.error(hp, "invalid time clamp policy");
                if (outClamp.equals("none") && outTime instanceof ConstantValue(double outValue) && (outValue < 0 || outValue > 1)
                    || inClamp.equals("none") && inTime instanceof ConstantValue(double inValue) && (inValue < 0 || inValue > 1)) throw document.error(hp, "time handles must be within [0, 1]");
                handles.add(new BezierHandle(outTime, scalar(document.requireElement(out, "value", hp + ".out"), hp + ".out.value", document), bool(out, "relative", false, hp + ".out", document), outClamp.equals("rescale_value"),
                    inTime, scalar(document.requireElement(in, "value", hp + ".in"), hp + ".in.value", document), bool(in, "relative", false, hp + ".in", document), inClamp.equals("rescale_value")));
            }
        }
        VectorValue out = optionalVector(raw, "out_tangent", componentCount, path, document), in = optionalVector(raw, "in_tangent", componentCount, path, document);
        if (interpolation == Interpolation.HERMITE && (out == null || in == null)) throw document.error(path, "Hermite tangents are required");
        return new Segment(interpolation, easing, number(raw, "tension", 0.5, path, document), optionalVector(raw, "previous", componentCount, path, document),
            optionalVector(raw, "following", componentCount, path, document), out, in, handles, controlOrder.equals("in_out"));
    }

    private Value value(JsonElement raw, Channel channel, int componentCount, String path, EmoteJsonDocument document) throws EmoteLoadException {
        if (channel == Channel.VALUE) {
            VectorValue vector = vector(raw, componentCount, false, path, document);
            if (componentCount == 4 && vector.components().stream().allMatch(component -> component instanceof ConstantValue(double value) && value == 0)) {
                throw document.error(path, "quaternion must not be zero");
            }
            return vector;
        }
        if (channel == Channel.VISIBLE) {
            if (raw.isJsonPrimitive() && raw.getAsJsonPrimitive().isBoolean()) return new ConstantVisibility(raw.getAsBoolean());
            ScalarValue expression = scalar(raw, path, document);
            if (!(expression instanceof MolangValue(String source, String molangPath))) throw document.error(path, "visibility requires boolean or Molang");
            return new MolangVisibility(source, molangPath);
        }
        JsonObject patch = document.requireObject(raw, path);
        List<String> remove = strings(document.optionalArray(patch, "remove", path), path + ".remove", document);
        for (String field : remove) if (RUNTIME_NBT_FIELDS.contains(field)) throw document.error(path + ".remove", "cannot remove runtime-owned field " + field);
        JsonElement merge = document.requireElement(patch, "merge", path);
        if (merge.isJsonPrimitive() && merge.getAsJsonPrimitive().isString()) return new ConstantNbtValue(compound(merge.getAsString(), path + ".merge", false, document, true), remove);
        ScalarValue expression = scalar(merge, path + ".merge", document);
        if (!(expression instanceof MolangValue(String source, String molangPath))) throw document.error(path + ".merge", "requires SNBT or Molang");
        return new MolangNbtValue(source, molangPath, remove);
    }

    private VectorValue vector(JsonElement raw, int componentCount, boolean literal, String path, EmoteJsonDocument document) throws EmoteLoadException {
        if (!raw.isJsonArray() || raw.getAsJsonArray().size() != componentCount) throw document.error(path, "must contain " + componentCount + " values");
        List<ScalarValue> values = new ArrayList<>();
        for (int i = 0; i < componentCount; i++) values.add(literal ? new ConstantValue(document.requireFiniteDouble(raw.getAsJsonArray().get(i), path + "[" + i + "]")) : scalar(raw.getAsJsonArray().get(i), path + "[" + i + "]", document));
        return new VectorValue(values);
    }

    private Events events(
        JsonObject input,
        Map<String, Node> nodes,
        int durationTicks,
        EmoteJsonDocument document
    ) throws EmoteLoadException {
        Map<String, List<Event>> phases = new HashMap<>();
        List<TimelineEvent> timeline = new ArrayList<>();
        for (var entry : input.entrySet()) {
            String phase = entry.getKey();
            String phasePath = "$.animation.events." + phase;
            if (!Set.of("start", "timeline", "loop", "stop").contains(phase)) throw document.error(phasePath, "unknown event phase");
            if (!entry.getValue().isJsonArray()) throw document.error(phasePath, "must be an array");
            List<Event> events = new ArrayList<>();
            JsonArray array = entry.getValue().getAsJsonArray();
            for (int i = 0; i < array.size(); i++) {
                String eventPath = phasePath + "[" + i + "]";
                JsonObject event = document.requireObject(array.get(i), eventPath);
                JsonObject source = document.requireObject(event, "source", eventPath);
                JsonObject origin = document.requireObject(event, "origin", eventPath);
                JsonObject action = document.requireObject(event, "action", eventPath);
                SourceType sourceType = enumeration(SourceType.class, nonempty(source, "type", eventPath + ".source", document), eventPath + ".source.type", document);
                String sourceNode = sourceType == SourceType.NODE ? nonempty(source, "node", eventPath + ".source", document) : null;
                String attachmentId = sourceType == SourceType.NODE ? nonempty(source, "attachment", eventPath + ".source", document) : null;
                if (sourceNode != null) {
                    Attachment sourceAttachment = document.requireNode(nodes, sourceNode, eventPath + ".source.node").attachments().get(attachmentId);
                    if (isNonDisplayAttachment(sourceAttachment) && !(sourceAttachment instanceof SkinAttachment)) throw document.error(eventPath + ".source.attachment", "requires an entity attachment");
                }
                OriginType originType = enumeration(OriginType.class, nonempty(origin, "type", eventPath + ".origin", document), eventPath + ".origin.type", document);
                String originNode = originType == OriginType.NODE ? nonempty(origin, "node", eventPath + ".origin", document) : null;
                if (originNode != null) document.requireNode(nodes, originNode, eventPath + ".origin.node");
                Vec3 offset = Vec3.ZERO;
                if (origin.has("offset")) {
                    var offsetComponents = vector(origin.get("offset"), 3, true, eventPath + ".origin.offset", document).components();
                    offset = new Vec3(((ConstantValue) offsetComponents.get(0)).value(), ((ConstantValue) offsetComponents.get(1)).value(), ((ConstantValue) offsetComponents.get(2)).value());
                }
                boolean useOriginRotation = origin.has("rotation");
                if (useOriginRotation && !nonempty(origin, "rotation", eventPath + ".origin", document).equals("origin")) throw document.error(eventPath + ".origin.rotation", "must be origin");
                String actionType = nonempty(action, "type", eventPath + ".action", document);
                Event parsed;
                if (actionType.equals("commands")) parsed = new Event(new CommandSource(sourceType, sourceNode, attachmentId), new CommandOrigin(originType, originNode, offset, useOriginRotation), strings(document.requireArray(action, "commands", eventPath + ".action"), eventPath + ".action.commands", document));
                else if (actionType.equals("external")) parsed = new Event(new CommandSource(sourceType, sourceNode, attachmentId), new CommandOrigin(originType, originNode, offset, useOriginRotation), List.of(), document.requireIdentifier(nonempty(action, "key", eventPath + ".action", document), eventPath + ".action.key"), document.requireElement(action, "data", eventPath + ".action"));
                else throw document.error(eventPath + ".action.type", "unknown action");
                if (phase.equals("timeline")) {
                    int tick = document.requireTicks(event, "time", eventPath, 0);
                    if (tick > durationTicks) throw document.error(eventPath + ".time", "must be within duration");
                    timeline.add(new TimelineEvent(tick, enumeration(Direction.class, text(event, "direction", "forward", eventPath, document), eventPath + ".direction", document), parsed));
                } else {
                    if (event.has("time") || event.has("direction")) throw document.error(eventPath, "time/direction require timeline phase");
                    events.add(parsed);
                }
            }
            phases.put(phase, events);
        }
        timeline.sort(Comparator.comparingDouble(TimelineEvent::tick));
        return new Events(
            phases.getOrDefault("start", List.of()), timeline, phases.getOrDefault("loop", List.of()), phases.getOrDefault("stop", List.of())
        );
    }

    private ScalarValue scalar(JsonElement value, String path, EmoteJsonDocument document) throws EmoteLoadException {
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) return new ConstantValue(document.requireFiniteDouble(value, path));
        JsonObject raw = document.requireObject(value, path);
        return new MolangValue(nonempty(raw, "molang", path, document), path + ".molang");
    }
    private ScalarValue delay(JsonObject raw, String key, EmoteJsonDocument document) throws EmoteLoadException {
        if (!raw.has(key)) return new ConstantValue(0);
        if (raw.get(key).isJsonObject()) return scalar(raw.get(key), "$.animation.playback." + key, document);
        return new ConstantValue(document.requireTicks(raw, key, "$.animation.playback", 0));
    }
    private String molang(JsonObject raw, String key, String path, EmoteJsonDocument document) throws EmoteLoadException {
        if (!raw.has(key)) return null;
        return nonempty(raw, key, path, document);
    }
    private CompoundTag compound(String raw, String path, boolean initial, EmoteJsonDocument document) throws EmoteLoadException { return compound(raw, path, initial, document, false); }
    private CompoundTag compound(String raw, String path, boolean initial, EmoteJsonDocument document, boolean patch) throws EmoteLoadException {
        CompoundTag tag;
        try { tag = TagParser.parseCompoundFully(raw); } catch (Exception e) { throw document.error(path, "invalid compound SNBT", e); }
        if (initial || patch) for (String field : tag.keySet()) if (RUNTIME_NBT_FIELDS.contains(field) || initial && CONTENT_FIELDS.contains(field)) throw document.error(path, "runtime-owned field " + field);
        return tag;
    }
    private List<String> strings(JsonArray raw, String path, EmoteJsonDocument document) throws EmoteLoadException {
        if (raw == null) return List.of();
        List<String> result = new ArrayList<>();
        for (int i = 0; i < raw.size(); i++) {
            if (document.isNotString(raw.get(i))) throw document.error(path + "[" + i + "]", "must be a string");
            result.add(raw.get(i).getAsString());
        }
        return result;
    }
    private VectorValue optionalVector(JsonObject raw, String key, int componentCount, String path, EmoteJsonDocument document) throws EmoteLoadException { return raw.has(key) ? vector(raw.get(key), componentCount, false, path + "." + key, document) : null; }
    private JsonObject object(JsonObject raw, String key, String path, EmoteJsonDocument document) throws EmoteLoadException { JsonObject o = document.optionalObject(raw, key, path); return o == null ? new JsonObject() : o; }
    private String text(JsonObject raw, String key, String fallback, String path, EmoteJsonDocument document) throws EmoteLoadException { return raw.has(key) ? document.requireString(raw, key, path) : fallback; }
    private String nonempty(JsonObject raw, String key, String path, EmoteJsonDocument document) throws EmoteLoadException { String s = document.requireString(raw, key, path); if (s.isBlank()) throw document.error(path + "." + key, "must not be blank"); return s; }
    private double number(JsonObject raw, String key, String path, EmoteJsonDocument document) throws EmoteLoadException { return document.requireFiniteDouble(document.requireElement(raw, key, path), path + "." + key); }
    private double number(JsonObject raw, String key, double fallback, String path, EmoteJsonDocument document) throws EmoteLoadException { return raw.has(key) ? number(raw, key, path, document) : fallback; }
    private boolean bool(JsonObject raw, String key, boolean fallback, String path, EmoteJsonDocument document) throws EmoteLoadException { return raw.has(key) ? document.requireBoolean(raw, key, path) : fallback; }
    private <E extends Enum<E>> E enumeration(Class<E> type, String raw, String path, EmoteJsonDocument document) throws EmoteLoadException {
        try { return Enum.valueOf(type, raw.toUpperCase(Locale.ROOT)); } catch (IllegalArgumentException e) { throw document.error(path, "unsupported value: " + raw); }
    }
}
