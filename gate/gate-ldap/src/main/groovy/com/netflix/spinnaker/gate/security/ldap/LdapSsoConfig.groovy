/*
 * Copyright 2017 Google, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License")
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.netflix.spinnaker.gate.security.ldap

import com.netflix.spinnaker.gate.security.AllowedAccountsSupport
import com.netflix.spinnaker.gate.security.LoginMechanism
import com.netflix.spinnaker.gate.security.LoginSecurityConfig
import com.netflix.spinnaker.gate.security.SpinnakerAuthConfig
import com.netflix.spinnaker.gate.services.AuthenticationService
import com.netflix.spinnaker.security.SpinnakerAuthorities
import org.apache.commons.lang3.StringUtils
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import org.springframework.ldap.core.DirContextAdapter
import org.springframework.ldap.core.DirContextOperations
import org.springframework.security.config.annotation.authentication.builders.AuthenticationManagerBuilder
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.core.GrantedAuthority
import org.springframework.security.core.userdetails.UserDetails
import org.springframework.security.ldap.userdetails.InetOrgPerson
import org.springframework.security.ldap.userdetails.UserDetailsContextMapper
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter
import org.springframework.security.web.authentication.www.BasicAuthenticationFilter
import org.springframework.security.web.savedrequest.HttpSessionRequestCache
import org.springframework.stereotype.Component

@ConditionalOnExpression('${ldap.enabled:false}')
@Configuration
@SpinnakerAuthConfig
@EnableWebSecurity
@Import(LoginSecurityConfig)
class LdapSsoConfig {

  @Autowired
  LdapConfigProps ldapConfigProps

  @Autowired
  LdapUserContextMapper ldapUserContextMapper

  @Autowired
  protected void configure(AuthenticationManagerBuilder auth) throws Exception {

    def ldapConfigurer =
      auth.ldapAuthentication()
        .contextSource()
        .url(ldapConfigProps.url)
        .managerDn(ldapConfigProps.managerDn)
        .managerPassword(ldapConfigProps.managerPassword)
        .and()
        .rolePrefix("")
        .groupSearchBase(ldapConfigProps.groupSearchBase)
        .userDetailsContextMapper(ldapUserContextMapper)

    if (ldapConfigProps.userDnPattern) {
      ldapConfigurer.userDnPatterns(ldapConfigProps.userDnPattern)
    }

    if (ldapConfigProps.userSearchBase) {
      ldapConfigurer.userSearchBase(ldapConfigProps.userSearchBase)
    }

    if (ldapConfigProps.userSearchFilter) {
      ldapConfigurer.userSearchFilter(ldapConfigProps.userSearchFilter)
    }
  }

  @Bean
  LoginMechanism ldapLoginMechanism(AuthenticationConfiguration authConfiguration) {
    LoginMechanism.of("ldap") { HttpSecurity http -> LdapSsoConfig.configureHttp(http, authConfiguration) }
  }

  private static void configureHttp(HttpSecurity http, AuthenticationConfiguration authConfiguration) throws Exception {
    def authenticationManager = authConfiguration.getAuthenticationManager()
    HttpSessionRequestCache requestCache = new HttpSessionRequestCache();
    requestCache.setMatchingRequestParameterName(null);
    // Configure request cache to save original requests
    http.formLogin(form -> form
        // Serve a branded login page instead of the default Spring Security one.
        // GET /login is rendered by LoginController, POST /login still processes the
        // username/password form. permitAll() grants access to the login page,
        // the login processing URL and the failure URL.
        .loginPage("/login")
        .permitAll())
      .requestCache(cache -> cache
        .requestCache(requestCache)
      )
    http.addFilterBefore(new BasicAuthenticationFilter(authenticationManager), UsernamePasswordAuthenticationFilter)
  }

  @Component
  static class LdapUserContextMapper implements UserDetailsContextMapper {

    @Autowired
    AuthenticationService authenticationService

    @Autowired
    AllowedAccountsSupport allowedAccountsSupport

    @Override
    UserDetails mapUserFromContext(DirContextOperations ctx, String username, Collection<? extends GrantedAuthority> authorities) {
      def roles = sanitizeRoles(authorities)
      authenticationService.loginWithRoles("ldap", username, roles)

      // InetOrgPerson carries the profile attributes. Its context constructor requires a uid
      // attribute, which not every directory has (e.g. Active Directory), so set the fields here.
      def essence = new InetOrgPerson.Essence()
      essence.dn = ctx.dn.toString()
      essence.username = username
      essence.mail = ctx.getStringAttribute("mail")
      essence.givenName = ctx.getStringAttribute("givenName")
      // Person requires cn and sn, but not every directory entry has them: don't fail the login
      essence.sn = ctx.getStringAttribute("sn") ?: ""
      essence.cn = [ctx.getStringAttribute("cn") ?: username] as String[]
      essence.password = ""
      essence.authorities = SpinnakerAuthorities.forRolesAndAccounts(roles, allowedAccountsSupport.filterAllowedAccounts(username, roles))
      return essence.createUserDetails()
    }

    @Override
    void mapUserToContext(UserDetails user, DirContextAdapter ctx) {
      throw new UnsupportedOperationException("Cannot save to LDAP server")
    }

    private static Set<String> sanitizeRoles(Collection<? extends GrantedAuthority> authorities) {
      authorities.findResults {
        StringUtils.removeStartIgnoreCase(it.authority, "ROLE_")?.toLowerCase()
      }
    }
  }

  @Component
  @ConfigurationProperties("ldap")
  static class LdapConfigProps {
    String url
    String managerDn
    String managerPassword
    String groupSearchBase

    String userDnPattern
    String userSearchBase
    String userSearchFilter
  }
}
