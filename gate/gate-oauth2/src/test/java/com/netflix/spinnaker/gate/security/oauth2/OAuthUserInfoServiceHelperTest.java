/*
 * Copyright 2025 OpsMx, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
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

package com.netflix.spinnaker.gate.security.oauth2;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import com.netflix.spinnaker.gate.security.AllowedAccountsSupport;
import com.netflix.spinnaker.gate.services.AuthenticationService;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest;
import org.springframework.security.oauth2.core.user.OAuth2User;

@ExtendWith(MockitoExtension.class)
public class OAuthUserInfoServiceHelperTest {

  @Mock private SpinnakerClaimsMapper claimsMapper;

  @Mock private AuthenticationService authenticationService;

  private OAuthUserInfoServiceHelper userInfoService;

  @BeforeEach
  void setUp() {
    // Manually instantiate the class to ensure correct injection
    userInfoService = new OAuthUserInfoServiceHelper(claimsMapper, authenticationService, null);
  }

  @Test
  void testIsServiceAccountValidServiceAccount() {
    Map<String, Object> details = new HashMap<>();
    details.put("email", "service@example.com");

    when(claimsMapper.serviceAccountEmail(details)).thenReturn("service@example.com");
    when(authenticationService.isServiceAccount("service@example.com")).thenReturn(true);

    assertThat(userInfoService.isServiceAccount(details)).isTrue();
  }

  @Test
  void testIsServiceAccountNotAServiceAccount() {
    Map<String, Object> details = new HashMap<>();
    details.put("email", "user@example.com");

    when(claimsMapper.serviceAccountEmail(details)).thenReturn("user@example.com");
    when(authenticationService.isServiceAccount("user@example.com")).thenReturn(false);

    assertThat(userInfoService.isServiceAccount(details)).isFalse();
  }

  @Test
  void shouldSupportsWhenGetUserInfoReturnsNullValue() {
    Map<String, Object> badAttributes = new HashMap<>();
    badAttributes.put("username", "test-user");
    badAttributes.put("firstName", null); // NPE trigger

    OAuth2User fakeUser = mock(OAuth2User.class);
    when(fakeUser.getAttributes()).thenReturn(badAttributes);
    when(claimsMapper.usernameAttribute()).thenReturn("username");
    when(claimsMapper.standardClaims(badAttributes)).thenReturn(Map.of());

    OAuth2UserRequest request = mock(OAuth2UserRequest.class);
    AllowedAccountsSupport allowedAccountsSupport = mock(AllowedAccountsSupport.class);
    OAuthUserInfoServiceHelper helper =
        spy(
            new OAuthUserInfoServiceHelper(
                claimsMapper, authenticationService, allowedAccountsSupport));
    String userName = "userName";
    List<String> roles = Collections.singletonList("ROLE_USER");
    SpinnakerClaimsMapper.ResolvedUserInfo userInfo =
        new SpinnakerClaimsMapper.ResolvedUserInfo(userName, roles);
    doReturn(userInfo).when(helper).getUserInfo(badAttributes, request);

    doReturn(Collections.singletonList("SOME_ACCOUNT"))
        .when(allowedAccountsSupport)
        .filterAllowedAccounts(userName, roles);

    assertThat(helper.toOAuth2User(fakeUser, request).getAttributes().get("firstName")).isNull();
  }

  @Test
  public void shouldExposeConfiguredProfileAttributesUnderStandardClaimNames() {
    OAuth2SsoConfig.UserInfoMapping mapping = new OAuth2SsoConfig.UserInfoMapping();
    mapping.setUsername("login");
    mapping.setEmail("mail");
    mapping.setFirstName("first");
    mapping.setLastName("last");
    SpinnakerClaimsMapper realClaimsMapper =
        new SpinnakerClaimsMapper(
            mapping, new OAuth2SsoConfig.UserInfoRequirements(), Optional.empty());
    AllowedAccountsSupport allowedAccountsSupport = mock(AllowedAccountsSupport.class);
    OAuthUserInfoServiceHelper helper =
        spy(
            new OAuthUserInfoServiceHelper(
                realClaimsMapper, authenticationService, allowedAccountsSupport));
    Map<String, Object> details =
        Map.of("login", "jdoe", "mail", "jdoe@example.com", "first", "Jane", "last", "Doe");
    OAuth2User provider = mock(OAuth2User.class);
    when(provider.getAttributes()).thenReturn(details);
    OAuth2UserRequest request = mock(OAuth2UserRequest.class);
    doReturn(new SpinnakerClaimsMapper.ResolvedUserInfo("jdoe", List.of()))
        .when(helper)
        .getUserInfo(details, request);

    OAuth2User user = helper.toOAuth2User(provider, request);

    assertThat(user.getName()).isEqualTo("jdoe");
    assertThat(user.<String>getAttribute("email")).isEqualTo("jdoe@example.com");
    assertThat(user.<String>getAttribute("given_name")).isEqualTo("Jane");
    assertThat(user.<String>getAttribute("family_name")).isEqualTo("Doe");
  }
}
