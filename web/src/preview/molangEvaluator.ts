import MolangParser from "molangjs/dist/molang.esm.js";
import { TICKS_PER_SECOND } from "../format/time";
import { ConversionError } from "../foundation/diagnostics";
import type { SharedValueResolverIR } from "../domain/animationIRCurves";
import { PREVIEW_RUNTIME_QUERY_VALUES, previewRuntimeQueryFunction, usesRuntimeMolangState } from "../format/molang/runtimeAnalysis";

export interface PreviewMolangContext {
  animationTimeSeconds: number;
  keyframeLerpTime: number;
  lifeTimeSeconds?: number;
  resolveValue?: SharedValueResolverIR;
}

const NUMERIC_LITERAL = /^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?$/;

export class PreviewMolangEvaluator {
  private readonly parser = new MolangParser();

  constructor() {
    this.parser.variableHandler = (key, _variables, args) => {
      if (args) {
        const value = previewRuntimeQueryFunction(key);
        if (value !== undefined) return value;
      }
      throw new Error(`references runtime Molang variable ${key}`);
    };
  }

  evaluate(expression: string | number, context: PreviewMolangContext): number {
    if (typeof expression === "number") return this.requireFinite(expression, expression);
    if (NUMERIC_LITERAL.test(expression.trim())) return this.requireFinite(Number(expression), expression);
    if (usesRuntimeMolangState(expression)) throw this.error(expression);

    try {
      const variables: Record<string, number | SharedValueResolverIR> = {
        ...PREVIEW_RUNTIME_QUERY_VALUES,
        "query.anim_time": context.animationTimeSeconds,
        "q.anim_time": context.animationTimeSeconds,
        "query.delta_time": 1 / TICKS_PER_SECOND,
        "q.delta_time": 1 / TICKS_PER_SECOND,
        "query.key_frame_lerp_time": context.keyframeLerpTime,
        "q.key_frame_lerp_time": context.keyframeLerpTime,
        "global.key_frame_lerp_time": context.keyframeLerpTime,
      };
      if (context.resolveValue) {
        variables["query.value"] = context.resolveValue;
        variables["q.value"] = context.resolveValue;
      }
      if (context.lifeTimeSeconds !== undefined) {
        variables["query.life_time"] = context.lifeTimeSeconds;
        variables["q.life_time"] = context.lifeTimeSeconds;
      }
      return this.requireFinite(this.parser.parse(expression, variables), expression);
    } catch (error) {
      if (error instanceof ConversionError) throw error;
      throw this.error(expression, error);
    }
  }

  private requireFinite(value: number, expression: string | number): number {
    if (Number.isFinite(value)) return value;
    throw this.error(expression, new Error("result is not finite"));
  }

  private error(expression: string | number, cause?: unknown): ConversionError {
    return new ConversionError("animation_preview", `Expression uses its base component: ${expression}`, "preview", cause === undefined ? undefined : { cause });
  }
}
