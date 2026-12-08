// Copyright (c) 2018, Google, Inc.
// Copyright (c) 2019, Noel Cower.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
//   Unless required by applicable law or agreed to in writing, software
//   distributed under the License is distributed on an "AS IS" BASIS,
//   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
//   See the License for the specific language governing permissions and
//   limitations under the License.

package gateclient

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"crypto/x509"
	"encoding/base64"
	"fmt"
	"io"
	"io/ioutil"
	"net/http"
	"net/http/cookiejar"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"syscall"

	"github.com/pkg/errors"
	"golang.org/x/crypto/ssh/terminal"
	"golang.org/x/oauth2"
	"golang.org/x/oauth2/google"
	"sigs.k8s.io/yaml"

	"github.com/spinnaker/spinnaker/spin/cmd/output"
	"github.com/spinnaker/spinnaker/spin/config"
	"github.com/spinnaker/spinnaker/spin/config/auth"
	iap "github.com/spinnaker/spinnaker/spin/config/auth/iap"
	gate "github.com/spinnaker/spinnaker/spin/gateapi"
	"github.com/spinnaker/spinnaker/spin/util"
	"github.com/spinnaker/spinnaker/spin/version"
)

const (
	// defaultConfigFileMode is the default file mode used for config files. This corresponds to
	// the Unix file permissions u=rw,g=,o= so that config files with cached tokens, at least by
	// default, are only readable by the user that owns the config file.
	defaultConfigFileMode os.FileMode = 0600 // u=rw,g=,o=
)

// GatewayClient is the wrapper with authentication
type GatewayClient struct {
	// The exported fields below should be set by anyone using a command
	// with an GatewayClient field. These are expected to be set externally
	// (not from within the command itself).

	// Generate Gate Api client.
	*gate.APIClient

	// Spin CLI configuration.
	Config config.Config

	// Context for OAuth2 access token.
	Context context.Context

	// This is the set of flags global to the command parser.
	gateEndpoint string

	ignoreCertErrors bool

	ignoreRedirects bool

	// Location of the spin config.
	configLocation string

	// Raw Http Client to do OAuth2 login.
	httpClient *http.Client

	ui output.Ui

	// Maximum time to wait (when polling) for a task to become completed.
	retryTimeout int
}

func (m *GatewayClient) GateEndpoint() string {
	if m.Config.Gate.Endpoint == "" && m.gateEndpoint == "" {
		return "http://localhost:8084"
	}
	if m.gateEndpoint != "" {
		return m.gateEndpoint
	}
	return m.Config.Gate.Endpoint
}

func (m *GatewayClient) RetryTimeout() int {
	if m.Config.Gate.RetryTimeout == 0 && m.retryTimeout == 0 {
		return 60
	}
	if m.retryTimeout != 0 {
		return m.retryTimeout
	}
	return m.Config.Gate.RetryTimeout
}

// Create new spinnaker gateway client with flag
func NewGateClient(ui output.Ui, gateEndpoint, defaultHeaders, configLocation string, ignoreCertErrors bool, ignoreRedirects bool, retryTimeout int) (*GatewayClient, error) {
	gateClient := &GatewayClient{
		gateEndpoint:     gateEndpoint,
		ignoreCertErrors: ignoreCertErrors,
		ignoreRedirects:  ignoreRedirects,
		ui:               ui,
		retryTimeout:     retryTimeout,
		Context:          context.Background(),
	}

	err := userConfig(gateClient, configLocation)
	if err != nil {
		return nil, err
	}

	// Api client initialization.
	httpClient, err := InitializeHTTPClient(gateClient.Config.Auth)
	if err != nil {
		ui.Error("Could not initialize http client, failing.")
		return nil, unwrapErr(ui, err)
	}

	// If IgnoreRedirects is set to true, CheckRedirect will return a special error type
	// 'ErrUseLastResponse', telling the client not to follow redirects
	if ignoreRedirects || (gateClient.Config.Auth != nil && gateClient.Config.Auth.IgnoreRedirects) {
		httpClient.CheckRedirect = func(req *http.Request, via []*http.Request) error {
			return http.ErrUseLastResponse
		}
	}

	var iapUpdated bool
	gateClient.Context, iapUpdated, err = ContextWithAuth(gateClient.Context, gateClient.Config.Auth)
	if err != nil {
		ui.Error(fmt.Sprintf("Context authentication failed: %v", err))
		return nil, unwrapErr(ui, err)
	}

	if ignoreCertErrors {
		if httpClient.Transport.(*http.Transport).TLSClientConfig == nil {
			httpClient.Transport.(*http.Transport).TLSClientConfig = &tls.Config{
				InsecureSkipVerify: true,
			}
		} else {
			httpClient.Transport.(*http.Transport).TLSClientConfig.InsecureSkipVerify = true
		}
	}

	// ContextWithAuth stores the IAP ID token in gate.ContextAccessToken, but the
	// generated gate client never consumes it, so inject the Bearer header at the
	// transport level for requests to the gate host. Without this, API calls reach
	// IAP unauthenticated and are redirected to the Google sign-in page, which
	// surfaces as "Could not reach Gate" / "undefined response type".
	// This must run after the TLS configuration above, which type-asserts
	// httpClient.Transport to *http.Transport.
	if gateClient.Config.Auth != nil && gateClient.Config.Auth.Enabled && gateClient.Config.Auth.Iap != nil {
		if iapToken, ok := gateClient.Context.Value(gate.ContextAccessToken).(string); ok && iapToken != "" {
			if gateURL, err := url.Parse(gateClient.GateEndpoint()); err == nil {
				httpClient.Transport = &bearerAuthTransport{
					next:     httpClient.Transport,
					gateHost: gateURL.Host,
					tokenFn:  func() string { return iapToken },
				}
			}
		}
	}

	gateClient.httpClient = httpClient
	updatedConfig := false
	updatedMessage := ""

	if gateClient.Config.Auth != nil && gateClient.Config.Auth.OAuth2 != nil {
		// The below will fail if the token is expired and there is no refresh token.
		// This may happen if refresh tokens are not supported on the identity provider
		if gateClient.Config.Auth.OAuth2.CachedToken != nil {
			token := gateClient.Config.Auth.OAuth2.CachedToken

			// The valid method below will return true if the token is set and not expired
			// So, to check if it is expired. The token has an internal method to do this, and it is done
			// as a part of the "Valid" method. So just use that, but ensure we are only checking if there
			// is indeed an access token set
			if token.AccessToken != "" && !token.Valid() && token.RefreshToken == "" {
				gateClient.Config.Auth.OAuth2.CachedToken = nil
			}
		}

		updatedConfig, err = authenticateOAuth2(ui.Output, httpClient, gateClient.GateEndpoint(), gateClient.Config.Auth)
		if err != nil {
			ui.Error(fmt.Sprintf("OAuth2 Authentication failed: %v", err))
			return nil, unwrapErr(ui, err)
		}

		// Set the access token in the context so it is sent as a Bearer token
		// on every API request, rather than relying solely on session cookies.
		if gateClient.Config.Auth.OAuth2.CachedToken != nil {
			gateClient.Context = context.WithValue(gateClient.Context, gate.ContextAccessToken, gateClient.Config.Auth.OAuth2.CachedToken.AccessToken)

			// The generated gate client never consumes ContextAccessToken, so
			// inject the Bearer header at the transport level for requests to
			// the gate host. Without this, API calls carry no Authorization
			// header at all and depend on a session cookie that a gate running
			// Spring Security oauth2Login() never issues to non-browser clients.
			if gateURL, err := url.Parse(gateClient.GateEndpoint()); err == nil {
				oauth2Config := gateClient.Config.Auth.OAuth2
				httpClient.Transport = &bearerAuthTransport{
					next:     httpClient.Transport,
					gateHost: gateURL.Host,
					tokenFn: func() string {
						if oauth2Config.CachedToken != nil {
							return oauth2Config.CachedToken.AccessToken
						}
						return ""
					},
				}
			}
		}

		updatedMessage = "Caching oauth2 token."
	}

	if gateClient.Config.Auth != nil && gateClient.Config.Auth.GoogleServiceAccount != nil {
		updatedConfig, err = authenticateGoogleServiceAccount(httpClient, gateClient.GateEndpoint(), gateClient.Config.Auth)
		if err != nil {
			ui.Error(fmt.Sprintf("Google service account authentication failed: %v", err))
			return nil, unwrapErr(ui, err)
		}
		updatedMessage = "Caching gsa token."
	}

	if iapUpdated {
		updatedConfig = true
		updatedMessage = "Caching IAP token."
	}

	if updatedConfig {
		ui.Info(updatedMessage)
		_ = gateClient.writeYAMLConfig()
	}

	if gateClient.Config.Auth != nil && gateClient.Config.Auth.Ldap != nil {
		if err = authenticateLdap(ui.Output, httpClient, gateClient.GateEndpoint(), gateClient.Config.Auth); err != nil {
			ui.Error(fmt.Sprintf("LDAP Authentication failed: %v", err))
			return nil, unwrapErr(ui, err)
		}
	}

	m := make(map[string]string)

	if defaultHeaders != "" {
		headers := strings.Split(defaultHeaders, ",")
		for _, element := range headers {
			header := strings.SplitN(element, "=", 2)
			if len(header) != 2 {
				return nil, fmt.Errorf("Bad default-header value, use key=value form: %s", element)
			}
			m[strings.TrimSpace(header[0])] = strings.TrimSpace(header[1])
		}
	}

	if gateClient.Config.Auth != nil && gateClient.Config.Auth.Enabled && gateClient.Config.Auth.ApiToken != nil {
		if !gateClient.Config.Auth.ApiToken.IsValid() {
			return nil, fmt.Errorf("incorrect API token configuration: token must not be empty")
		}
		m["X-Spinnaker-Token"] = gateClient.Config.Auth.ApiToken.Token
	}

	// Parse gate endpoint URL to extract host and scheme for OpenAPI Generator configuration
	gateURL, err := url.Parse(gateClient.GateEndpoint())
	if err != nil {
		ui.Error(fmt.Sprintf("Invalid Gate endpoint URL: %v", err))
		return nil, err
	}

	cfg := &gate.Configuration{
		Host:          gateURL.Host,
		Scheme:        gateURL.Scheme,
		DefaultHeader: m,
		UserAgent:     fmt.Sprintf("%s/%s", version.UserAgent, version.String()),
		HTTPClient:    httpClient,
		Servers: gate.ServerConfigurations{
			{
				URL:         gateClient.GateEndpoint(),
				Description: "Spinnaker Gate API",
			},
		},
	}
	gateClient.APIClient = gate.NewAPIClient(cfg)

	// TODO: Verify version compatibility between Spin CLI and Gate.
	_, _, err = gateClient.VersionControllerAPI.GetVersion(gateClient.Context).Execute()
	if err != nil {
		ui.Error("Could not reach Gate, please ensure it is running. Failing.")
		return nil, err
	}

	return gateClient, nil
}

// unwrapErr will convert any errors made with `errors.Wrap` into ui.Error calls
// and return the wrapped error. This allows for some error handling inside
// functions that do not have access to a `ui` object.
func unwrapErr(ui output.Ui, err error) error {
	if e := errors.Unwrap(err); e != nil {
		ui.Error(e.Error())
		return e
	}
	return err
}

func userConfig(gateClient *GatewayClient, configLocation string) error {
	if configLocation != "" {
		gateClient.configLocation = configLocation
	} else {
		userHome, err := os.UserHomeDir()
		if err != nil {
			gateClient.ui.Error("Could not read current user home directory from environment, failing.")
			return err
		}
		gateClient.configLocation = filepath.Join(userHome, ".spin", "config")
	}

	yamlFile, err := ioutil.ReadFile(gateClient.configLocation)
	// Please note that https://github.com/spinnaker/spin/pull/243 introduced better coding standards and
	// as a result, your auth config needs to match the struct tags through all the config structs
	// e.g. the struct tags for oauth in the config are set in the local oauth package here
	// but unmarshal to an upstream oauth package, so the cached token needs to match
	// https://godoc.org/golang.org/x/oauth2#Token
	if yamlFile != nil {
		err = yaml.UnmarshalStrict([]byte(os.ExpandEnv(string(yamlFile))), &gateClient.Config)
		if err != nil {
			gateClient.ui.Error(fmt.Sprintf("Could not deserialize config file with contents: %s, failing.", yamlFile))
			return err
		}
	} else {
		gateClient.Config = config.Config{}
	}
	return nil
}

// bearerAuthTransport injects the cached OAuth2 access token as a Bearer
// Authorization header on requests to the gate host that do not already
// carry one. Scoped to the gate host so the token is not replayed to other
// hosts on redirects (e.g. the identity provider).
type bearerAuthTransport struct {
	next     http.RoundTripper
	gateHost string
	tokenFn  func() string
}

func (b *bearerAuthTransport) RoundTrip(req *http.Request) (*http.Response, error) {
	if req.Header.Get("Authorization") == "" && req.URL.Host == b.gateHost {
		if token := b.tokenFn(); token != "" {
			req = req.Clone(req.Context())
			req.Header.Set("Authorization", "Bearer "+token)
		}
	}
	return b.next.RoundTrip(req)
}

// InitializeHTTPClient will return an *http.Client configured with
// optional TLS keys as specified in the auth.Config
func InitializeHTTPClient(auth *auth.Config) (*http.Client, error) {
	cookieJar, _ := cookiejar.New(nil)
	client := http.Client{
		Jar:       cookieJar,
		Transport: http.DefaultTransport.(*http.Transport).Clone(),
	}

	if auth == nil || !auth.Enabled || auth.X509 == nil {
		return &client, nil
	}

	X509 := auth.X509
	client.Transport.(*http.Transport).TLSClientConfig = &tls.Config{
		InsecureSkipVerify: auth.IgnoreCertErrors,
	}

	if !X509.IsValid() {
		// Misconfigured.
		return nil, errors.New("Incorrect x509 auth configuration.\nMust specify certPath/keyPath or cert/key pair.")
	}

	if X509.CertPath != "" && X509.KeyPath != "" {
		certPath, err := util.ExpandHomeDir(X509.CertPath)
		if err != nil {
			return nil, err
		}
		keyPath, err := util.ExpandHomeDir(X509.KeyPath)
		if err != nil {
			return nil, err
		}

		cert, err := tls.LoadX509KeyPair(certPath, keyPath)
		if err != nil {
			return nil, err
		}

		clientCA, err := ioutil.ReadFile(certPath)
		if err != nil {
			return nil, err
		}

		return initializeX509Config(client, clientCA, cert), nil
	}

	if X509.Cert != "" && X509.Key != "" {
		certBytes := []byte(X509.Cert)
		keyBytes := []byte(X509.Key)
		cert, err := tls.X509KeyPair(certBytes, keyBytes)
		if err != nil {
			return nil, err
		}

		return initializeX509Config(client, certBytes, cert), nil
	}

	// Misconfigured.
	return nil, errors.New("Incorrect x509 auth configuration.\nMust specify certPath/keyPath or cert/key pair.")
}

// Authenticate is helper function to attempt to authenticate with OAuth2,
// Google Service Account or LDAP as configured in the auth.Config.
func Authenticate(output func(string), httpClient *http.Client, endpoint string, auth *auth.Config) (updatedConfig bool, err error) {
	updatedConfig, err = authenticateOAuth2(output, httpClient, endpoint, auth)
	if updatedConfig || err != nil {
		return updatedConfig, err
	}

	updatedConfig, err = authenticateGoogleServiceAccount(httpClient, endpoint, auth)
	if updatedConfig || err != nil {
		return updatedConfig, err
	}

	if err = authenticateLdap(output, httpClient, endpoint, auth); err != nil {
		return false, err
	}
	return false, nil
}

// ContextWithAuth will set context variables that maybe necessary for IAP or Basic
// authentication per-request.  This can be used in conjunction with AddAuthHeaders
// to ensure auth headers from the context are added to all requests.
// Returns: context, whether config was updated (for IAP token caching), error.
func ContextWithAuth(ctx context.Context, auth *auth.Config) (context.Context, bool, error) {
	if auth != nil && auth.Enabled && auth.Iap != nil {
		accessToken, updated, err := authenticateIAP(auth)
		ctx = context.WithValue(ctx, gate.ContextAccessToken, accessToken)
		return ctx, updated, err
	} else if auth != nil && auth.Enabled && auth.Basic != nil {
		if !auth.Basic.IsValid() {
			return nil, false, errors.New("Incorrect Basic auth configuration. Must include username and password.")
		}
		ctx = context.WithValue(ctx, gate.ContextBasicAuth, gate.BasicAuth{
			UserName: auth.Basic.Username,
			Password: auth.Basic.Password,
		})
		return ctx, false, nil
	}
	return ctx, false, nil
}

// AddAuthHeaders will use the context variables to set via ContextWithAuth
// to add any necessary authentication headers to the request.
func AddAuthHeaders(ctx context.Context, req *http.Request) error {
	if ctx == nil {
		return nil
	}

	// add context to the request
	req = req.WithContext(ctx)

	// Walk through any authentication.

	// OAuth2 authentication
	if tok, ok := ctx.Value(gate.ContextOAuth2).(oauth2.TokenSource); ok {
		// We were able to grab an oauth2 token from the context
		latestToken, err := tok.Token()
		if err != nil {
			return err
		}
		latestToken.SetAuthHeader(req)
	}

	// Basic HTTP Authentication
	if auth, ok := ctx.Value(gate.ContextBasicAuth).(gate.BasicAuth); ok {
		req.SetBasicAuth(auth.UserName, auth.Password)
	}

	// AccessToken Authentication
	if auth, ok := ctx.Value(gate.ContextAccessToken).(string); ok {
		req.Header.Add("Authorization", "Bearer "+auth)
	}
	return nil
}

func initializeX509Config(client http.Client, clientCA []byte, cert tls.Certificate) *http.Client {
	clientCertPool := x509.NewCertPool()
	clientCertPool.AppendCertsFromPEM(clientCA)

	client.Transport.(*http.Transport).TLSClientConfig.MinVersion = tls.VersionTLS12
	client.Transport.(*http.Transport).TLSClientConfig.PreferServerCipherSuites = true
	client.Transport.(*http.Transport).TLSClientConfig.Certificates = []tls.Certificate{cert}
	return &client
}

func authenticateOAuth2(output func(string), httpClient *http.Client, endpoint string, auth *auth.Config) (configUpdated bool, err error) {
	if auth != nil && auth.Enabled && auth.OAuth2 != nil {
		OAuth2 := auth.OAuth2
		if !OAuth2.IsValid() {
			// TODO(jacobkiefer): Improve this error message.
			return false, errors.New("incorrect OAuth2 auth configuration")
		}

		config := &oauth2.Config{
			ClientID:     OAuth2.ClientId,
			ClientSecret: OAuth2.ClientSecret,
			RedirectURL:  oauth2RedirectURL,
			Scopes:       OAuth2.Scopes,
			Endpoint: oauth2.Endpoint{
				AuthURL:  OAuth2.AuthUrl,
				TokenURL: OAuth2.TokenUrl,
			},
		}
		var newToken *oauth2.Token

		if auth.OAuth2.CachedToken != nil {
			// Look up cached credentials to save oauth2 roundtrip.
			token := auth.OAuth2.CachedToken
			tokenSource := config.TokenSource(context.Background(), token)
			newToken, err = tokenSource.Token()
			if err != nil {
				return false, errors.Wrapf(err, "Could not refresh token from source: %v", tokenSource)
			}
		} else {
			// Do roundtrip.
			listeners, err := listenForOAuth2Callback(oauth2CallbackAddrs)
			if err != nil {
				return false, err
			}
			// Offer the manual paste only on a terminal: a piped stdin may carry
			// input for the command itself.
			var paste io.Reader
			if terminal.IsTerminal(int(syscall.Stdin)) {
				paste = os.Stdin
			}
			newToken, err = runAuthorizationCodeFlow(output, config, OAuth2.ShouldForceConsent(), listeners, paste)
			if err != nil {
				return false, err
			}
		}
		OAuth2.CachedToken = newToken
		err = login(httpClient, endpoint, auth.OAuth2.Provider, newToken.AccessToken)
		if err != nil {
			return false, err
		}
		return true, nil
	}
	return false, nil
}

func authenticateIAP(auth *auth.Config) (string, bool, error) {
	iapConfig := auth.Iap
	return iap.GetIapToken(iapConfig)
}

func authenticateGoogleServiceAccount(httpClient *http.Client, endpoint string, auth *auth.Config) (updatedConfig bool, err error) {
	if auth == nil {
		return false, nil
	}

	gsa := auth.GoogleServiceAccount
	if !gsa.IsEnabled() {
		return false, nil
	}

	if gsa.CachedToken != nil && gsa.CachedToken.Valid() {
		return false, login(httpClient, endpoint, "google", gsa.CachedToken.AccessToken)
	}
	gsa.CachedToken = nil

	var source oauth2.TokenSource
	if gsa.File == "" {
		source, err = google.DefaultTokenSource(context.Background(), "profile", "email")
	} else {
		serviceAccountJSON, ferr := ioutil.ReadFile(gsa.File)
		if ferr != nil {
			return false, ferr
		}
		source, err = google.JWTAccessTokenSourceFromJSON(serviceAccountJSON, "https://accounts.google.com/o/oauth2/v2/auth")
	}
	if err != nil {
		return false, err
	}

	token, err := source.Token()
	if err != nil {
		return false, err
	}

	if err := login(httpClient, endpoint, "google", token.AccessToken); err != nil {
		return false, err
	}

	gsa.CachedToken = token
	return true, nil
}

func login(httpClient *http.Client, endpoint string, provider string, accessToken string) error {
	loginURL := endpoint + "/login"
	if provider != "" {
		// OAuth endpoints changed post 2025.2 and now require specifying a provider
		loginURL = endpoint + "/login/oauth2/code/" + provider
	}
	loginReq, err := http.NewRequest("GET", loginURL, nil)
	if err != nil {
		return err
	}
	loginReq.Header.Set("Authorization", fmt.Sprintf("Bearer %s", accessToken))
	_, err = httpClient.Do(loginReq) // Login to establish session.
	if err != nil {
		return errors.New(fmt.Sprintf("login failed: %s", err))
	}
	return nil
}

func authenticateLdap(output func(string), httpClient *http.Client, endpoint string, auth *auth.Config) error {
	if auth != nil && auth.Enabled && auth.Ldap != nil {
		if auth.Ldap.Username == "" {
			auth.Ldap.Username = prompt(output, "Username:")
		}

		if auth.Ldap.Password == "" {
			auth.Ldap.Password = securePrompt(output, "Password:")
		}

		if !auth.Ldap.IsValid() {
			return errors.New("Incorrect LDAP auth configuration. Must include username and password.")
		}

		form := url.Values{}
		form.Add("username", auth.Ldap.Username)
		form.Add("password", auth.Ldap.Password)

		loginReq, err := http.NewRequest("POST", endpoint+"/login", strings.NewReader(form.Encode()))
		loginReq.Header.Set("Content-Type", "application/x-www-form-urlencoded")
		if err != nil {
			return err
		}

		_, err = httpClient.Do(loginReq) // Login to establish session.

		if err != nil {
			return errors.New("ldap authentication failed")
		}
	}

	return nil
}

// writeYAMLConfig writes an updated YAML configuration file to the receiver's config file location.
// It returns an error, but the error may be ignored.
func (m *GatewayClient) writeYAMLConfig() error {
	// Write updated config file with u=rw,g=,o= permissions by default.
	// The default permissions should only be used if the file no longer exists.
	err := writeYAML(&m.Config, m.configLocation, defaultConfigFileMode)
	if err != nil {
		m.ui.Warn(fmt.Sprintf("Error caching oauth2 token: %v", err))
	}
	return err
}

func writeYAML(v interface{}, dest string, defaultMode os.FileMode) error {
	// Write config with cached token
	buf, err := yaml.Marshal(v)
	if err != nil {
		return err
	}

	mode := defaultMode
	info, err := os.Stat(dest)
	if err != nil && !os.IsNotExist(err) {
		return nil
	} else {
		// Preserve existing file mode
		mode = info.Mode()
	}

	return ioutil.WriteFile(dest, buf, mode)
}

// generateCodeVerifier generates an OAuth2 code verifier
// in accordance to https://www.oauth.com/oauth2-servers/pkce/authorization-request and
// https://tools.ietf.org/html/rfc7636#section-4.1.
func generateCodeVerifier() (verifier string, code string, err error) {
	randomBytes := make([]byte, 64)
	if _, err := rand.Read(randomBytes); err != nil {
		return "", "", errors.Wrap(err, "Could not generate random string for code_verifier")
	}
	verifier = base64.RawURLEncoding.EncodeToString(randomBytes)
	verifierHash := sha256.Sum256([]byte(verifier))
	code = base64.RawURLEncoding.EncodeToString(verifierHash[:]) // Slice for type conversion
	return verifier, code, nil
}

func prompt(output func(string), inputMsg string) string {
	reader := bufio.NewReader(os.Stdin)
	output(inputMsg)
	text, _ := reader.ReadString('\n')
	return strings.TrimSpace(text)
}

func securePrompt(output func(string), inputMsg string) string {
	output(inputMsg)
	byteSecret, _ := terminal.ReadPassword(int(syscall.Stdin))
	secret := string(byteSecret)
	return strings.TrimSpace(secret)
}
