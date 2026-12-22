/*
 * Copyright 2014 Netflix, Inc.
 * Copyright (c) 2017, 2018, Oracle Corporation and/or its affiliates. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.netflix.spinnaker.igor.build

import com.netflix.spinnaker.igor.config.GoogleCloudBuildProperties
import com.netflix.spinnaker.igor.gitlabci.service.GitlabCiService
import com.netflix.spinnaker.igor.jenkins.service.JenkinsService
import com.netflix.spinnaker.igor.model.BuildServiceProvider
import com.netflix.spinnaker.igor.service.BuildService
import com.netflix.spinnaker.igor.service.BuildServices
import com.netflix.spinnaker.kork.web.exceptions.NotFoundException
import groovy.util.logging.Slf4j
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.security.access.prepost.PostFilter
import org.springframework.security.access.prepost.PreAuthorize
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestMethod
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.HandlerMapping
import org.springframework.web.util.UriUtils

import jakarta.servlet.http.HttpServletRequest

/**
 * A controller that provides jenkins information
 */
@RestController
@Slf4j
class InfoController {

    @Autowired
    BuildCache buildCache

    @Autowired
    BuildServices buildServices

    @Autowired(required = false)
    GoogleCloudBuildProperties gcbProperties

    @RequestMapping(value = ['/masters', '/masters/'], method = RequestMethod.GET)
    @PostFilter("hasPermission(filterObject, 'BUILD_SERVICE', 'READ')")
    List<String> listMasters(@RequestParam(value = "type", defaultValue = "") String type) {

        BuildServiceProvider providerType = (type == "") ? null : BuildServiceProvider.valueOf(type.toUpperCase())
        //Filter by provider type if it is specified
        if (providerType) {
            return buildServices.getServiceNames(providerType)
        } else {
            return buildServices.getServiceNames()
        }
    }

    @RequestMapping(value = ['/buildServices', 'buildServices/'], method = RequestMethod.GET)
    List<BuildService> getAllBuildServices() {
      List<BuildService> allBuildServices = new ArrayList<>(buildServices.allBuildServices)
      // GCB accounts are not part of com.netflix.spinnaker.igor.service.BuildServices class.
      if (gcbProperties != null) {
        allBuildServices.addAll(gcbProperties.getGcbBuildServices())
      }

      return allBuildServices
    }

    @RequestMapping(value = ['/jobs/{master:.+}', '/jobs/{master:.+}/'], method = RequestMethod.GET)
    @PreAuthorize("hasPermission(#master, 'BUILD_SERVICE', 'READ')")
    List<String> getJobs(@PathVariable String master) {
        def buildService = buildServices.getService(master)
        if (buildService == null) {
            throw new NotFoundException("Master '${master}' does not exist")
        }

        if (buildService instanceof JenkinsService) {
            JenkinsService jenkinsService = (JenkinsService) buildService
            def jobList = []
            def recursiveGetJobs

            recursiveGetJobs = { list, prefix = "" ->
                if (prefix) {
                    prefix = prefix + "/job/"
                }
                list.each {
                    if (it.list == null || it.list.empty) {
                        jobList << prefix + it.name
                    } else {
                        recursiveGetJobs(it.list, prefix + it.name)
                    }
                }
            }
            recursiveGetJobs(jenkinsService.jobs.list)

            return jobList
        } else if (buildService instanceof GitlabCiService
                && ((GitlabCiService) buildService).isListProjectsLive()) {
            // GitLab CI projects are listed live from GitLab (like Jenkins' job tree), so a newly
            // integrated instance's projects appear in the dropdown immediately. The shared
            // buildCache path below only contains projects that have had a successful pipeline
            // (cached for cachedJobTTLDays, default 60), which would otherwise hide valid projects
            // and retain stale ones after membership changes. Can be turned off per master with
            // gitlab-ci.masters[].listProjectsLive=false, which falls through to the cache below.
            // TODO: a short-lived (about 60s) cache around getProjects() would avoid a GitLab call
            // on every dropdown open. Deferred from the review of #8461; no tracking issue yet.
            GitlabCiService gitlabCiService = (GitlabCiService) buildService
            return gitlabCiService.getProjects().collect { String.valueOf(it.id) }
        } else {
            return buildCache.getJobNames(master)
        }
    }

    @RequestMapping(value = ['/jobs/{master}/**'])
    @PreAuthorize("hasPermission(#master, 'BUILD_SERVICE', 'READ')")
    Object getJobConfig(@PathVariable(name="master") String master, HttpServletRequest request) {
        def job = (String) request.getAttribute(
            HandlerMapping.PATH_WITHIN_HANDLER_MAPPING_ATTRIBUTE).split('/').drop(3).collect { UriUtils.decode(it, 'UTF-8') }.join('/')
        def service = buildServices.getService(master)
        if (service == null) {
            throw new NotFoundException("Master '${master}' does not exist")
        }
        return service.getJobConfig(job)
    }

}
