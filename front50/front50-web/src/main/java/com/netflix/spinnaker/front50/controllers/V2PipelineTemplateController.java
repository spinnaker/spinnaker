/*
 * Copyright 2018 Google, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 */

package com.netflix.spinnaker.front50.controllers;

import static com.netflix.spinnaker.front50.api.model.pipeline.Pipeline.TYPE_TEMPLATED;
import static com.netflix.spinnaker.front50.config.controllers.PipelineTemplateWriteConfig.AUTHORIZE_WRITE;
import static com.netflix.spinnaker.front50.model.pipeline.TemplateConfiguration.TemplateSource.SPINNAKER_PREFIX;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.annotations.VisibleForTesting;
import com.netflix.spinnaker.front50.api.model.pipeline.Pipeline;
import com.netflix.spinnaker.front50.exception.BadRequestException;
import com.netflix.spinnaker.front50.exceptions.DuplicateEntityException;
import com.netflix.spinnaker.front50.exceptions.InvalidEntityException;
import com.netflix.spinnaker.front50.exceptions.InvalidRequestException;
import com.netflix.spinnaker.front50.model.pipeline.PipelineDAO;
import com.netflix.spinnaker.front50.model.pipeline.PipelineTemplate;
import com.netflix.spinnaker.front50.model.pipeline.PipelineTemplateDAO;
import com.netflix.spinnaker.front50.model.pipeline.V2TemplateConfiguration;
import com.netflix.spinnaker.kork.web.exceptions.NotFoundException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.codec.binary.Hex;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v2/pipelineTemplates")
@Slf4j
public class V2PipelineTemplateController {

  // TODO(jacobkiefer): (PLACEHOLDER) Decide on the final set of supported tags.
  private static final List<String> VALID_TEMPLATE_TAGS =
      Arrays.asList("latest", "stable", "unstable", "experimental", "test", "canary");

  @Autowired(required = false)
  PipelineTemplateDAO pipelineTemplateDAO = null;

  @Autowired PipelineDAO pipelineDAO;

  @Autowired ObjectMapper objectMapper;

  // TODO(louisjimenez): Deprecated. Will be replaced with /versions endpoint starting with 1.19.
  @RequestMapping(value = "", method = RequestMethod.GET)
  List<PipelineTemplate> list(
      @RequestParam(required = false, value = "scopes") List<String> scopes) {
    return (List<PipelineTemplate>) getPipelineTemplateDAO().getPipelineTemplatesByScope(scopes);
  }

  @RequestMapping(value = "versions", method = RequestMethod.GET)
  Map<String, List<PipelineTemplate>> listVersions(
      @RequestParam(required = false, value = "scopes") List<String> scopes) {
    return getPipelineTemplateDAO().getPipelineTemplatesByScope(scopes).stream()
        .filter(pt -> pt.getOrDefault("schema", "").equals("v2"))
        .collect(Collectors.groupingBy(PipelineTemplate::undecoratedId));
  }

  @PreAuthorize(AUTHORIZE_WRITE)
  @RequestMapping(value = "", method = RequestMethod.POST)
  void save(
      @RequestParam(value = "tag", required = false) String tag,
      @RequestBody PipelineTemplate pipelineTemplate) {

    if (StringUtils.isEmpty(tag)) {
      tag = pipelineTemplate.getTag();
    }

    if (StringUtils.isNotEmpty(tag)) {
      validatePipelineTemplateTag(tag);
    }

    String baseId = pipelineTemplate.undecoratedId();
    validateMutableId(baseId);
    String templateId = formatId(baseId, tag, null);
    pipelineTemplate.remove("digest");
    if (StringUtils.isNotEmpty(tag)) {
      pipelineTemplate.setTag(tag);
    }

    checkForDuplicatePipelineTemplate(templateId);
    checkForWriteDependents(templateId, pipelineTemplate, tag);
    getPipelineTemplateDAO().create(templateId, pipelineTemplate);
    pipelineTemplate = saveDigest(saveLatest(pipelineTemplate, tag));
  }

  @PreAuthorize(AUTHORIZE_WRITE)
  @RequestMapping(value = "{id}", method = RequestMethod.PUT)
  PipelineTemplate update(
      @PathVariable String id,
      @RequestParam(value = "tag", required = false) String tag,
      @RequestBody PipelineTemplate pipelineTemplate) {

    if (StringUtils.isEmpty(tag)) {
      tag = pipelineTemplate.getTag();
    }

    if (StringUtils.isNotEmpty(tag)) {
      validatePipelineTemplateTag(tag);
    }

    String baseId = pipelineTemplate.undecoratedId();
    validateMutableId(id);
    validateMutableId(baseId);
    PipelineTemplateDAO dao = getPipelineTemplateDAO();
    if (!dao.storageKey(id).equals(dao.storageKey(baseId))) {
      throw new InvalidEntityException("The path and body pipeline template ids must match");
    }

    String templateId = formatId(baseId, tag, null);
    checkForWriteDependents(templateId, pipelineTemplate, tag);
    pipelineTemplate.remove("digest");
    pipelineTemplate.setTag(tag);
    pipelineTemplate.setLastModified(System.currentTimeMillis());
    // TODO(jacobkiefer): setLastModifiedBy() user here for Fiat?

    getPipelineTemplateDAO().update(templateId, pipelineTemplate);
    pipelineTemplate = saveDigest(saveLatest(pipelineTemplate, tag));
    return pipelineTemplate;
  }

  @RequestMapping(value = "{id}", method = RequestMethod.GET)
  PipelineTemplate get(
      @PathVariable String id,
      @RequestParam(value = "tag", required = false) String tag,
      @RequestParam(value = "digest", required = false) String digest) {
    String templateId = formatId(id, tag, digest);
    // We don't need to surface our internal accounting information to the user.
    // This would muddle the API and probably be bug-friendly.
    PipelineTemplate foundTemplate = getPipelineTemplateDAO().findById(templateId);
    foundTemplate.remove("digest");
    foundTemplate.remove("tag");

    return foundTemplate;
  }

  @PreAuthorize(AUTHORIZE_WRITE)
  @RequestMapping(value = "{id}", method = RequestMethod.DELETE)
  void delete(
      @PathVariable String id,
      @RequestParam(value = "tag", required = false) String tag,
      @RequestParam(value = "digest", required = false) String digest) {
    String templateId = formatId(id, tag, digest);
    // TODO(jacobkiefer): Refactor dependent config checking once we replace templateSource with
    // Artifact(s).
    checkForDependentConfigs(templateId);
    getPipelineTemplateDAO().delete(templateId);
  }

  @RequestMapping(value = "{id}/dependentPipelines", method = RequestMethod.GET)
  List<Pipeline> listDependentPipelines(@PathVariable String id) {
    List<String> dependentConfigsIds = getDependentConfigs(id);

    return pipelineDAO.all().stream()
        .filter(pipeline -> dependentConfigsIds.contains(pipeline.getId()))
        .collect(Collectors.toList());
  }

  @VisibleForTesting
  List<String> getDependentConfigs(String templateId) {
    return getDependentConfigs(source -> source.startsWith(SPINNAKER_PREFIX + templateId));
  }

  private List<String> getDependentConfigs(Predicate<String> matchesReference) {
    List<String> dependentConfigIds = new ArrayList<>();

    pipelineDAO.all().stream()
        .filter(pipeline -> pipeline.getType() != null && pipeline.getType().equals(TYPE_TEMPLATED))
        .forEach(
            templatedPipeline -> {
              String source;
              try {

                V2TemplateConfiguration config =
                    objectMapper.convertValue(templatedPipeline, V2TemplateConfiguration.class);
                source = config.getTemplate().getReference();
              } catch (Exception e) {
                return;
              }

              if (source != null && matchesReference.test(source)) {
                dependentConfigIds.add(templatedPipeline.getId());
              }
            });
    return dependentConfigIds;
  }

  @VisibleForTesting
  void checkForDependentConfigs(String templateId) {
    rejectDependentConfigs(getDependentConfigs(templateId));
  }

  private void checkForWriteDependents(
      String templateId, PipelineTemplate pipelineTemplate, String tag) {
    PipelineTemplateDAO dao = getPipelineTemplateDAO();
    String target = dao.storageKey(templateId);
    String latest = shouldWriteLatest(tag) ? dao.storageKey(latestId(pipelineTemplate)) : null;
    rejectDependentConfigs(
        getDependentConfigs(
            source -> {
              if (!source.startsWith(SPINNAKER_PREFIX)) {
                return false;
              }
              String key = dao.storageKey(source.substring(SPINNAKER_PREFIX.length()));
              return key.equals(target) || key.equals(latest);
            }));
  }

  private void rejectDependentConfigs(List<String> dependentConfigIds) {
    if (!dependentConfigIds.isEmpty()) {
      throw new InvalidRequestException(
          "The following pipeline configs"
              + " depend on this template: "
              + String.join(", ", dependentConfigIds));
    }
  }

  private void checkForDuplicatePipelineTemplate(String id) {
    try {
      getPipelineTemplateDAO().findById(id);
    } catch (NotFoundException e) {
      return;
    }
    throw new DuplicateEntityException("A pipeline template with the id " + id + " already exists");
  }

  @VisibleForTesting
  public String computeSHA256Digest(PipelineTemplate pipelineTemplate) {
    Map<String, Object> sortedMap = (Map<String, Object>) sortObjectRecursive(pipelineTemplate);
    try {
      String jsonPayload = objectMapper.writeValueAsString(sortedMap).replaceAll("\\s+", "");
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      byte[] hashBytes = digest.digest(jsonPayload.getBytes(StandardCharsets.UTF_8));
      return Hex.encodeHexString(hashBytes);
    } catch (NoSuchAlgorithmException | JsonProcessingException e) {
      throw new InvalidRequestException(
          String.format(
              "Computing digest for pipeline template %s failed. Nested exception is %s",
              pipelineTemplate.undecoratedId(), e));
    }
  }

  private Object sortObjectRecursive(Object initialObj) {
    if (initialObj instanceof Map) {
      Map<String, Object> initialMap = (Map<String, Object>) initialObj;
      TreeMap<String, Object> sortedMap = new TreeMap<>();
      initialMap.forEach((k, v) -> sortedMap.put(k, sortObjectRecursive(v)));
      return sortedMap;
    } else if (initialObj instanceof List) {
      List initialList = (List) initialObj;
      return initialList.stream().map(this::sortObjectRecursive).collect(Collectors.toList());
    } else {
      return initialObj;
    }
  }

  private PipelineTemplateDAO getPipelineTemplateDAO() {
    if (pipelineTemplateDAO == null) {
      throw new BadRequestException(
          "Pipeline Templates are not supported with your current storage backend");
    }
    return pipelineTemplateDAO;
  }

  private static void validateMutableId(String id) {
    if (StringUtils.isBlank(id)) {
      throw new InvalidEntityException("A pipeline template requires an id");
    }
    if (id.contains(":") || id.contains("@")) {
      throw new InvalidEntityException("Use a base pipeline template id without a tag or digest");
    }
  }

  private void validatePipelineTemplateTag(String tag) {
    if (!VALID_TEMPLATE_TAGS.contains(tag)) {
      throw new InvalidRequestException(
          String.format(
              "The provided tag %s is not supported." + " Pipeline template tag must be one of %s",
              tag, VALID_TEMPLATE_TAGS));
    }
  }

  private String formatId(String id, String tag, String digest) {
    if (StringUtils.isNotEmpty(digest) && StringUtils.isNotEmpty(tag)) {
      throw new InvalidRequestException(
          "Cannot query pipeline by 'tag' and 'digest' simultaneously. Specify one of 'tag' or 'digest'.");
    }

    if (StringUtils.isNotEmpty(digest)) {
      return String.format("%s@sha256:%s", id, digest);
    } else if (StringUtils.isNotEmpty(tag)) {
      return String.format("%s:%s", id, tag);
    } else {
      return id;
    }
  }

  private PipelineTemplate saveDigest(PipelineTemplate template) {
    PipelineTemplate pipelineTemplate = new PipelineTemplate();
    pipelineTemplate.putAll(template);
    // Clear front50 accounting information when computing digests.
    pipelineTemplate.remove("digest");
    String lastModifiedBy = pipelineTemplate.removeLastModifiedBy();
    Long lastModified = pipelineTemplate.removeLastModified();

    String digest = computeSHA256Digest(pipelineTemplate);
    String digestId = String.format("%s@sha256:%s", pipelineTemplate.undecoratedId(), digest);
    pipelineTemplate.setDigest(digest);
    try {
      checkForDuplicatePipelineTemplate(digestId);
    } catch (DuplicateEntityException dee) {
      log.debug("Duplicate pipeline digest calculated, not updating key {}", digestId);
      return pipelineTemplate;
    }

    // Re-insert front50 last updated accounting info.
    if (lastModified != null) {
      pipelineTemplate.setLastModified(lastModified);
    }
    if (StringUtils.isNotEmpty(lastModifiedBy)) {
      pipelineTemplate.setLastModifiedBy(lastModifiedBy);
    }

    getPipelineTemplateDAO().create(digestId, pipelineTemplate);
    return pipelineTemplate;
  }

  private PipelineTemplate saveLatest(PipelineTemplate template, String tag) {
    if (!shouldWriteLatest(tag)) {
      return template;
    }
    PipelineTemplate latest = new PipelineTemplate();
    latest.putAll(template);
    latest.setTag("latest");
    getPipelineTemplateDAO().update(latestId(template), latest);
    log.debug("Wrote latest tag for template: {}", template.undecoratedId());
    return latest;
  }

  private static boolean shouldWriteLatest(String tag) {
    return !"latest".equals(tag);
  }

  private static String latestId(PipelineTemplate pipelineTemplate) {
    return String.format("%s:latest", pipelineTemplate.undecoratedId());
  }
}
