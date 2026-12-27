(function (root, factory) {
  const api = factory();
  if (typeof module === "object" && module.exports) module.exports = api;
  if (root) root.HaloAiModelSelection = api;
})(typeof globalThis !== "undefined" ? globalThis : this, function () {
  "use strict";

  function normalizeOption(item) {
    const annotations = item.metadata?.annotations || item.annotations || {};
    const isDefault = item.default === true
      || item.isDefault === true
      || item.defaultModel === true
      || item.spec?.default === true
      || item.status?.default === true
      || annotations["ai.halo.run/default"] === "true"
      || annotations["aifoundation.halo.run/default"] === "true";
    return {
      name: item.name || item.metadata?.name || item.value,
      label: item.displayName || item.label || item.name || item.metadata?.name || item.modelId || item.value,
      modelType: String(item.modelType || item.type || item.spec?.modelType || "").toLowerCase(),
      enabled: item.enabled !== false && item.available !== false && item.spec?.enabled !== false,
      isDefault,
      raw: item,
    };
  }

  function isImageModelType(type) {
    const value = String(type || "").toLowerCase().replace(/[-_\s]/g, "");
    return value === "image" || value === "imagegeneration" || value === "texttoimage";
  }

  function isLanguageModelType(type) {
    const value = String(type || "").toLowerCase().replace(/[-_\s]/g, "");
    return !value || value === "language" || value === "chat" || value === "multimodal" || value === "vision";
  }

  function isMultimodalModel(model) {
    const raw = model?.raw || {};
    const type = String(model?.modelType || "").toLowerCase().replace(/[-_\s]/g, "");
    if (typeof raw.capabilities?.language?.imageInput === "boolean") return raw.capabilities.language.imageInput;
    return type === "multimodal"
      || type === "vision"
      || (Array.isArray(raw.features) && raw.features.includes("vision"))
      || raw.multimodal === true
      || raw.vision === true
      || raw.supportsVision === true
      || raw.supportsImage === true
      || raw.capabilities?.vision === true
      || raw.capabilities?.multimodal === true
      || raw.capabilities?.imageInput === true
      || raw.spec?.multimodal === true
      || raw.spec?.vision === true
      || raw.spec?.supportsImage === true;
  }

  function modelPool(models, policy, kind) {
    const allowed = new Set(Array.isArray(policy.allowedModels) ? policy.allowedModels.filter(Boolean) : []);
    return models.filter((model) => {
      if (!model.enabled || (allowed.size && !allowed.has(model.name))) return false;
      if (kind === "image") return isImageModelType(model.modelType);
      return isLanguageModelType(model.modelType) && (kind !== "multimodal" || isMultimodalModel(model));
    });
  }

  function defaultModel(pool, policy, slots, kind) {
    const field = kind === "image" ? "defaultImageModel"
      : kind === "multimodal" ? "defaultMultimodalModel" : "defaultLanguageModel";
    const byName = (name) => pool.find((item) => item.name === name);
    if (policy[field + "Mode"] === "custom") return byName(policy[field]);
    // A failed fetch differs from an older response with no slots for this capability.
    if (!slots) return undefined;
    const name = kind === "image" ? slots.imageGenerationModelName : slots.languageModelName;
    if (name) return byName(name);
    const legacy = pool.filter((item) => item.isDefault);
    return legacy.length === 1 ? legacy[0] : undefined;
  }

  function supportsImageUrl(model) {
    const sources = model?.raw?.capabilities?.language?.inputSources;
    // Older model metadata may omit inputSources. Only reject an explicit restriction.
    return !Array.isArray(sources) || !sources.length
      || sources.some((source) => String(source).trim().toLowerCase() === "url");
  }

  return { normalizeOption, modelPool, defaultModel, supportsImageUrl };
});
