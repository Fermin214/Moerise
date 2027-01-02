package moerise

import (
	"encoding/json"
	"reflect"

	"github.com/google/jsonschema-go/jsonschema"
)

type openAPIParam struct {
	Name        string
	In          string
	Required    bool
	Description string
	Schema      map[string]any
}

type openAPIOp struct {
	Method      string
	Path        string
	OperationID string
	Security    []map[string][]string
	Parameters  []openAPIParam
	RequestRef  string
	Responses   map[string]any
}

type openAPIErrorDetail struct {
	Code      string `json:"code"`
	Message   string `json:"message"`
	Retryable bool   `json:"retryable"`
	RequestID string `json:"request_id"`
	Positions []int  `json:"positions,omitempty"`
}

type openAPIErrorResponse struct {
	Error openAPIErrorDetail `json:"error"`
}

type openAPILiveness struct {
	Status  string `json:"status"`
	Version string `json:"version"`
}

type openAPIReadiness struct {
	Status string `json:"status"`
}

type openAPIIdentity struct {
	InstanceID string   `json:"instance_id"`
	User       string   `json:"user"`
	Credential string   `json:"credential"`
	Scopes     []string `json:"scopes"`
	Timezone   string   `json:"timezone"`
	APIVersion string   `json:"api_version"`
}

type openAPICapabilities struct {
	Version       string         `json:"version"`
	Telemetry     map[string]any `json:"telemetry"`
	Sync          map[string]any `json:"sync"`
	LoginMethods  []string       `json:"login_methods"`
	Notes         string         `json:"notes"`
	SetupRequired bool           `json:"setup_required"`
}

type openAPIClientTags struct {
	Tags []TagCount `json:"tags"`
}

type openAPIClientCalendar struct {
	Month string     `json:"month"`
	Days  []DayCount `json:"days"`
}

type openAPINotificationList struct {
	Notifications []Notification `json:"notifications"`
}

type openAPIJobResponse struct {
	Job Job `json:"job"`
}

type openAPIWalkNext struct {
	Name string   `json:"name"`
	Path []string `json:"path,omitempty"`
}

type openAPIWalkStart struct {
	Name *string `json:"name,omitempty"`
}

type openAPIDeleteNote struct {
	SourceHash string `json:"source_hash"`
}

type openAPIModelCheckRequest struct {
	Version  int64                      `json:"version"`
	Settings *openAPIEmbeddingCandidate `json:"settings,omitempty"`
	Secrets  *openAPIEmbeddingSecret    `json:"secrets,omitempty"`
}

type openAPIEmbeddingCandidate struct {
	Embedding map[string]json.RawMessage `json:"embedding"`
}

type openAPIEmbeddingSecret struct {
	APIKey *SecretUpdate `json:"embedding_api_key,omitempty"`
}

type openAPIChannelCheckRequest struct {
	Version  int64                         `json:"version"`
	Target   string                        `json:"target"`
	Settings *openAPIChannelCandidate      `json:"settings,omitempty"`
	Secrets  *openAPISettingsSecretUpdates `json:"secrets,omitempty"`
}

type openAPIChannelCandidate struct {
	Channel map[string]json.RawMessage `json:"channel"`
}

type openAPISettingsSecretUpdates struct {
	QQAppSecret       *SecretUpdate `json:"qq_app_secret,omitempty"`
	WebhookAppSecret  *SecretUpdate `json:"webhook_app_secret,omitempty"`
	EmbeddingAPIKey   *SecretUpdate `json:"embedding_api_key,omitempty"`
	AppSecret         *SecretUpdate `json:"app_secret,omitempty"`
	VerificationToken *SecretUpdate `json:"verification_token,omitempty"`
	EncryptKey        *SecretUpdate `json:"encrypt_key,omitempty"`
	WebhookURL        *SecretUpdate `json:"webhook_url,omitempty"`
	WebhookSecret     *SecretUpdate `json:"webhook_secret,omitempty"`
	BotToken          *SecretUpdate `json:"bot_token,omitempty"`
}

var openAPITypeOptions = &jsonschema.ForOptions{
	TypeSchemas: map[reflect.Type]*jsonschema.Schema{
		reflect.TypeFor[json.RawMessage](): {},
		reflect.TypeFor[[]byte]():          {Type: "string", Format: "byte"},
		reflect.TypeFor[int64]():           {Type: "integer", Format: "int64"},
	},
}

func schemaFrom[T any]() json.RawMessage {
	schema, err := jsonschema.For[T](openAPITypeOptions)
	if err != nil {
		panic(err)
	}
	return normalizeSchemaObject(schema)
}

func normalizeSchemaObject(schema *jsonschema.Schema) json.RawMessage {
	data, err := json.Marshal(schema)
	if err != nil {
		panic(err)
	}
	return json.RawMessage(data)
}

func openAPIRefSchema(name string) json.RawMessage {
	data, _ := json.Marshal(map[string]any{"$ref": "#/components/schemas/" + name})
	return json.RawMessage(data)
}

func buildOpenAPISchemas() map[string]json.RawMessage {
	anySchema := json.RawMessage(`{}`)
	clientNoteRef := openAPIRefSchema("Note")
	clientNotePageRef := openAPIRefSchema("NotePage")
	schemas := map[string]json.RawMessage{
		"AttachmentReceipt":         schemaFrom[AttachmentReceipt](),
		"ClientAttachment":          schemaFrom[map[string]any](),
		"ClientAttachmentInput":     schemaFrom[CreateAttachment](),
		"UploadedAttachment":        schemaFrom[UploadedAttachment](),
		"ClientCalendar":            schemaFrom[openAPIClientCalendar](),
		"ClientChannelCheckRequest": schemaFrom[openAPIChannelCheckRequest](),
		"ClientCapabilities":        schemaFrom[openAPICapabilities](),
		"ClientCreateNote":          schemaFrom[ClientCreateNote](),
		"ClientDayCount":            schemaFrom[DayCount](),
		"ClientDeleteNote":          schemaFrom[openAPIDeleteNote](),
		"ClientLogin":               schemaFrom[ClientLogin](),
		"ClientModelCheck":          schemaFrom[ClientModelCheck](),
		"ClientModelCheckRequest":   schemaFrom[openAPIModelCheckRequest](),
		"ClientModelStatus":         schemaFrom[ClientModelStatus](),
		"ClientModels":              schemaFrom[ClientModels](),
		"ClientNote":                clientNoteRef,
		"ClientNotePage":            clientNotePageRef,
		"ClientProductSettings":     schemaFrom[ProductSettings](),
		"ClientReviewBatch":         openAPIRefSchema("ReviewBatch"),
		"ClientReviewItem":          openAPIRefSchema("ReviewItem"),
		"ClientSearchHit":           openAPIRefSchema("SearchHit"),
		"ClientSearchPage":          schemaFrom[ClientSearchPage](),
		"ClientSearchRequest":       schemaFrom[ClientSearchRequest](),
		"ClientSession":             schemaFrom[SessionIdentity](),
		"DesktopLANStatus":          schemaFrom[DesktopLANStatus](),
		"DesktopLANUpdate":          schemaFrom[DesktopLANUpdate](),
		"LANPairing":                schemaFrom[LANPairing](),
		"LANExchangeRequest":        schemaFrom[LANExchangeRequest](),
		"ClientSetup":               schemaFrom[accountSetup](),
		"ClientPasswordUpdate":      schemaFrom[changePasswordRequest](),
		"ClientAccountUpdate":       schemaFrom[updateAccountRequest](),
		"ClientTrashPage":           schemaFrom[trashPage](),
		"APITokenList":              schemaFrom[apiTokenList](),
		"CreateAPIToken":            schemaFrom[createAPITokenRequest](),
		"CreatedAPIToken":           schemaFrom[createdAPIToken](),
		"OAuthInspectRequest":       schemaFrom[oauthInspectInput](),
		"OAuthInspectResponse":      schemaFrom[oauthInspectResponse](),
		"OAuthAuthorizeRequest":     schemaFrom[oauthAuthorizeInput](),
		"OAuthAuthorizeResponse":    schemaFrom[oauthAuthorizeResponse](),
		"NoteRevisionList":          schemaFrom[noteRevisionList](),
		"RollbackNotesRequest":      schemaFrom[rollbackNotesRequest](),
		"RollbackNotesResult":       schemaFrom[rollbackNotesResult](),
		"ClientImportSummary":       schemaFrom[importSummary](),
		"ClientImportFinish":        schemaFrom[finishImportRequest](),
		"ClientSettingsPatch":       json.RawMessage(`{"type":"object","additionalProperties":true}`),
		"ClientTagCount":            schemaFrom[TagCount](),
		"ClientTags":                schemaFrom[openAPIClientTags](),
		"ClientUpdateNote":          schemaFrom[UpdateNote](),
		"ClientWalkNext":            schemaFrom[openAPIWalkNext](),
		"ClientWalkResponse":        openAPIRefSchema("WalkResponse"),
		"ClientWalkStart":           schemaFrom[openAPIWalkStart](),
		"CreateAttachmentRequest":   schemaFrom[CreateAttachment](),
		"ErrorDetail":               schemaFrom[openAPIErrorDetail](),
		"ErrorResponse":             schemaFrom[openAPIErrorResponse](),
		"Identity":                  schemaFrom[openAPIIdentity](),
		"Job":                       schemaFrom[Job](),
		"JobCount":                  schemaFrom[JobCount](),
		"JobResponse":               schemaFrom[openAPIJobResponse](),
		"Liveness":                  schemaFrom[openAPILiveness](),
		"BoughBounds":               schemaFrom[BoughBounds](),
		"BoughBranch":               schemaFrom[BoughBranch](),
		"BoughChainPoint":           schemaFrom[BoughChainPoint](),
		"BoughLabel":                schemaFrom[BoughLabel](),
		"BoughMoss":                 schemaFrom[BoughMoss](),
		"MapLink":                   schemaFrom[MapLink](),
		"MapPoint":                  schemaFrom[MapPoint](),
		"MapResponse":               schemaFrom[MapResponse](),
		"Note":                      schemaFrom[Note](),
		"NotePage":                  schemaFrom[NotePage](),
		"Notification":              schemaFrom[Notification](),
		"NotificationDetail":        schemaFrom[NotificationDetail](),
		"EmptyRequest":              schemaFrom[struct{}](),
		"NotificationList":          schemaFrom[openAPINotificationList](),
		"PrivateBotStatus":          schemaFrom[botStatus](),
		"Readiness":                 schemaFrom[openAPIReadiness](),
		"RelatedRequest":            schemaFrom[RelatedRequest](),
		"RelatedResponse":           schemaFrom[RelatedResponse](),
		"ReviewBatch":               schemaFrom[ReviewBatch](),
		"ReviewItem":                schemaFrom[ReviewItem](),
		"SearchHit":                 schemaFrom[SearchHit](),
		"SearchMatch":               schemaFrom[SearchMatch](),
		"SearchRequest":             schemaFrom[SearchRequest](),
		"SearchResponse":            schemaFrom[SearchResponse](),
		"SearchSemantic":            schemaFrom[SearchSemantic](),
		"SettingsSecretOperation":   schemaFrom[SecretUpdate](),
		"SettingsSecretStatus":      schemaFrom[SecretStatus](),
		"SettingsSecretUpdates":     schemaFrom[openAPISettingsSecretUpdates](),
		"SettingsUpdate":            schemaFrom[SettingsUpdate](),
		"SettingsView":              schemaFrom[SettingsView](),
		"SyncNotesResponse":         schemaFrom[SyncNotesResponse](),
		"SyncStatus":                schemaFrom[SyncStatus](),
		"VectorGeneration":          schemaFrom[VectorGeneration](),
		"VectorIndexStatus":         schemaFrom[VectorIndexStatus](),
		"WalkRequest":               schemaFrom[WalkRequest](),
		"WalkResponse":              schemaFrom[WalkResponse](),
	}
	var product map[string]any
	if err := json.Unmarshal(schemas["ClientProductSettings"], &product); err == nil {
		product["additionalProperties"] = true
		if raw, err := json.Marshal(product); err == nil {
			schemas["ClientProductSettings"] = raw
		}
	}
	_ = anySchema
	return schemas
}

func buildOpenAPISpec() []byte {
	extSec := []map[string][]string{{"HTTPBearer": {}}}
	appSec := []map[string][]string{{"BrowserSession": {}}, {"LocalBrowserSession": {}}}
	publicSec := []map[string][]string{}
	queryParam := func(name, kind, def string) openAPIParam {
		schema := map[string]any{"type": kind}
		if def != "" {
			switch kind {
			case "boolean":
				schema["default"] = def == "true"
			case "integer":
				schema["default"] = json.Number(def)
			default:
				schema["default"] = def
			}
		}
		return openAPIParam{Name: name, In: "query", Schema: schema}
	}
	pathParam := func(name string) openAPIParam {
		return openAPIParam{Name: name, In: "path", Required: true, Schema: map[string]any{"type": "string"}}
	}
	headerParam := func(name string, required bool) openAPIParam {
		return openAPIParam{Name: name, In: "header", Required: required, Schema: map[string]any{"type": "string"}}
	}

	jsonResp := func(desc, ref string) map[string]any {
		return map[string]any{
			"description": desc,
			"content": map[string]any{
				"application/json": map[string]any{"schema": map[string]any{"$ref": ref}},
			},
		}
	}
	schemaResp := func(desc, media string, schema map[string]any) map[string]any {
		return map[string]any{
			"description": desc,
			"content": map[string]any{
				media: map[string]any{"schema": schema},
			},
		}
	}
	descResp := func(desc string) map[string]any {
		return map[string]any{"description": desc}
	}
	stdResponses := func(okCode, okSchema string, codes ...string) map[string]any {
		resps := map[string]any{}
		if okSchema != "" {
			resps[okCode] = jsonResp("OK", okSchema)
		} else {
			resps[okCode] = descResp("OK")
		}
		for _, code := range codes {
			resps[code] = jsonResp(code, "#/components/schemas/ErrorResponse")
		}
		return resps
	}
	noteWriteResponses := func(okCodes []string, okSchema string, codes ...string) map[string]any {
		resps := map[string]any{}
		for _, code := range okCodes {
			if okSchema != "" {
				resps[code] = jsonResp(code, okSchema)
			} else {
				resps[code] = descResp(code)
			}
		}
		for _, code := range codes {
			resps[code] = jsonResp(code, "#/components/schemas/ErrorResponse")
		}
		return resps
	}
	feishuOK := schemaResp("OK", "application/json", map[string]any{
		"oneOf": []map[string]any{
			{"type": "object", "required": []string{"challenge"}, "properties": map[string]any{"challenge": map[string]any{"type": "string"}}},
			{"type": "object", "required": []string{"code"}, "properties": map[string]any{"code": map[string]any{"type": "integer", "const": 0}}},
		},
	})
	mapRebuildOK := schemaResp("Queued", "application/json", map[string]any{
		"type":                 "object",
		"properties":           map[string]any{"status": map[string]any{"type": "string", "const": "queued"}},
		"required":             []string{"status"},
		"additionalProperties": false,
	})
	appWrite := []openAPIParam{headerParam("Origin", true), headerParam("X-CSRF-Token", true)}
	uploadFilename := headerParam(attachmentFilenameHeader, false)
	uploadFilename.Description = "Original filename percent-encoded as UTF-8. Overrides the multipart file part filename when provided."
	passwordResponses := stdResponses("200", "#/components/schemas/ClientSession", "401", "403", "404", "415", "422", "429", "500", "503")
	passwordResponses["204"] = descResp("Password changed, sign in again")
	trashWrite := append([]openAPIParam{pathParam("memo_id")}, appWrite...)
	exportResponse := stdResponses("200", "", "401", "403", "404", "500", "503")
	exportResponse["200"] = schemaResp("ZIP archive", "application/zip", map[string]any{"type": "string", "format": "binary"})

	ops := []openAPIOp{
		{"GET", "/health/live", "live_health_live_get", nil, nil, "", stdResponses("200", "#/components/schemas/Liveness", "500")},
		{"GET", "/health/ready", "ready_health_ready_get", nil, nil, "", map[string]any{
			"200": jsonResp("Ready", "#/components/schemas/Readiness"),
			"500": jsonResp("500", "#/components/schemas/ErrorResponse"),
			"503": jsonResp("Degraded", "#/components/schemas/Readiness"),
		}},
		{"GET", "/api/ext/v1/me", "me_api_ext_v1_me_get", extSec, nil, "", stdResponses("200", "#/components/schemas/Identity", "401", "403", "404", "422", "500", "503")},
		{"GET", "/api/ext/v1/notes", "notes_api_ext_v1_notes_get", extSec, []openAPIParam{
			queryParam("state", "string", ""), queryParam("include_archived", "boolean", "false"), queryParam("page_size", "integer", "20"), queryParam("page_token", "string", ""),
		}, "", stdResponses("200", "#/components/schemas/NotePage", "401", "403", "404", "422", "500", "503")},
		{"GET", "/api/ext/v1/notes/{memo_id}", "note_api_ext_v1_notes__memo_id__get", extSec, []openAPIParam{pathParam("memo_id")}, "", stdResponses("200", "#/components/schemas/Note", "401", "403", "404", "422", "500", "503")},
		{"GET", "/api/ext/v1/notes/{memo_id}/related", "related_api_ext_v1_notes_memo_id_related_get", extSec, []openAPIParam{
			pathParam("memo_id"), queryParam("tags", "string", ""), queryParam("state", "string", ""), queryParam("include_archived", "boolean", "false"), queryParam("limit", "integer", "10"),
		}, "", stdResponses("200", "#/components/schemas/RelatedResponse", "401", "403", "404", "405", "409", "422", "500", "503")},
		{"GET", "/api/ext/v1/sync", "sync_status_api_ext_v1_sync_get", extSec, nil, "", stdResponses("200", "#/components/schemas/SyncStatus", "401", "403", "404", "422", "500", "503")},
		{"GET", "/api/ext/v1/sync/notes", "notes_sync_api_ext_v1_get", extSec, []openAPIParam{
			queryParam("cursor", "string", ""), queryParam("limit", "integer", "50"),
		}, "", stdResponses("200", "#/components/schemas/SyncNotesResponse", "401", "403", "404", "422", "500", "503")},
		{"GET", "/api/ext/v1/jobs/{job_id}", "job_api_ext_v1_jobs__job_id__get", extSec, []openAPIParam{pathParam("job_id")}, "", stdResponses("200", "#/components/schemas/JobResponse", "401", "403", "404", "422", "500", "503")},
		{"GET", "/api/ext/v1/search/index", "search_index_api_ext_v1_search_index_get", extSec, nil, "", stdResponses("200", "#/components/schemas/VectorIndexStatus", "401", "403", "405", "500")},
		{"POST", "/api/ext/v1/search", "search_api_ext_v1_search_post", extSec, nil, "#/components/schemas/SearchRequest", stdResponses("200", "#/components/schemas/SearchResponse", "401", "403", "405", "422", "500", "503")},
		{"POST", "/api/ext/v1/discovery/walk", "walk_api_ext_v1_discovery_walk_post", extSec, nil, "#/components/schemas/WalkRequest", stdResponses("200", "#/components/schemas/WalkResponse", "401", "403", "404", "405", "409", "422", "503")},
		{"GET", "/api/ext/v1/reviews/daily", "daily_review_api_ext_v1_reviews_daily_get", extSec, nil, "", stdResponses("200", "#/components/schemas/ReviewBatch", "401", "403", "404", "422", "500", "503")},
		{"GET", "/api/ext/v1/reviews/{batch_id}", "review_batch_api_ext_v1_reviews_batch_id_get", extSec, []openAPIParam{pathParam("batch_id")}, "", stdResponses("200", "#/components/schemas/ReviewBatch", "401", "403", "404", "422", "500", "503")},
		{"POST", "/mcp", "mcp_post", extSec, nil, "object", map[string]any{
			"200": schemaResp("OK", "application/json", map[string]any{"type": "object"}),
			"202": descResp("Notification accepted"), "400": descResp("Invalid protocol request"),
			"401": descResp("Invalid extension credential"), "403": descResp("Origin rejected"),
			"404": descResp("No active external credentials"), "503": descResp("Native source unavailable"),
			"405": descResp("Method not supported"), "406": descResp("Unsupported Accept header"),
			"413": descResp("Request exceeds 16 MiB"), "415": descResp("Unsupported Content-Type"),
		}},
		{"POST", "/hooks/feishu", "hooks_feishu_post", publicSec, nil, "object", map[string]any{
			"200": feishuOK,
			"401": descResp("Invalid platform authentication"), "409": descResp("Message payload changed"),
			"422": descResp("Invalid event"), "500": descResp("Event could not be persisted"),
		}},
		{"POST", "/api/app/v1/session", "client_login", publicSec, []openAPIParam{headerParam("Origin", true)}, "#/components/schemas/ClientLogin", stdResponses("200", "#/components/schemas/ClientSession", "401", "403", "404", "409", "415", "422", "429", "500", "501", "503")},
		{"POST", "/api/app/v1/setup", "client_setup", publicSec, appWrite[:1], "#/components/schemas/ClientSetup", stdResponses("204", "", "403", "404", "415", "422", "500")},
		{"PATCH", "/api/app/v1/account", "client_update_account", appSec, appWrite, "#/components/schemas/ClientAccountUpdate", stdResponses("200", "#/components/schemas/ClientSession", "401", "403", "404", "415", "422", "500", "503")},
		{"POST", "/api/app/v1/account/password", "client_change_password", appSec, appWrite, "#/components/schemas/ClientPasswordUpdate", passwordResponses},
		{"GET", "/api/app/v1/export", "client_export_notes", appSec, nil, "", exportResponse},
		{"POST", "/api/app/v1/import/preview", "client_import_preview", appSec, append([]openAPIParam{queryParam("format", "string", "auto")}, appWrite...), "archive", stdResponses("200", "#/components/schemas/ClientImportSummary", "401", "403", "404", "413", "422", "500", "503")},
		{"POST", "/api/app/v1/import/commit", "client_import_commit", appSec, appWrite, "#/components/schemas/ClientImportFinish", stdResponses("200", "#/components/schemas/ClientImportSummary", "401", "403", "404", "413", "415", "422", "500", "503")},
		{"POST", "/api/app/v1/import/cancel", "client_import_cancel", appSec, appWrite, "#/components/schemas/ClientImportFinish", stdResponses("204", "", "401", "403", "404", "415", "422", "500", "503")},
		{"GET", "/api/app/v1/trash", "client_trash", appSec, nil, "", stdResponses("200", "#/components/schemas/ClientTrashPage", "401", "403", "404", "500", "503")},
		{"GET", "/.well-known/oauth-protected-resource/mcp", "oauth_protected_resource_mcp", publicSec, nil, "", map[string]any{
			"200": schemaResp("OK", "application/json", map[string]any{"type": "object"}),
			"404": descResp("OAuth unavailable"),
		}},
		{"GET", "/.well-known/oauth-authorization-server", "oauth_authorization_server", publicSec, nil, "", map[string]any{
			"200": schemaResp("OK", "application/json", map[string]any{"type": "object"}),
			"404": descResp("OAuth unavailable"),
		}},
		{"POST", "/oauth/token", "oauth_token", publicSec, nil, "oauth-token-form", map[string]any{
			"200": schemaResp("OK", "application/json", map[string]any{
				"type":     "object",
				"required": []string{"access_token", "token_type", "expires_in"},
				"properties": map[string]any{
					"access_token":  map[string]any{"type": "string"},
					"token_type":    map[string]any{"type": "string"},
					"expires_in":    map[string]any{"type": "integer"},
					"refresh_token": map[string]any{"type": "string"},
					"scope":         map[string]any{"type": "string"},
				},
			}),
			"400": schemaResp("OAuth protocol error", "application/json", map[string]any{
				"type":     "object",
				"required": []string{"error"},
				"properties": map[string]any{
					"error":             map[string]any{"type": "string"},
					"error_description": map[string]any{"type": "string"},
				},
			}),
			"401": descResp("Client authentication rejected"),
			"404": descResp("OAuth unavailable"),
		}},
		{"POST", "/api/app/v1/oauth/inspect", "client_oauth_inspect", appSec, appWrite, "#/components/schemas/OAuthInspectRequest", stdResponses("200", "#/components/schemas/OAuthInspectResponse", "401", "403", "404", "415", "422", "500", "503")},
		{"POST", "/api/app/v1/oauth/authorize", "client_oauth_authorize", appSec, appWrite, "#/components/schemas/OAuthAuthorizeRequest", stdResponses("200", "#/components/schemas/OAuthAuthorizeResponse", "401", "403", "404", "415", "422", "500", "503")},
		{"GET", "/api/app/v1/ai/tokens", "client_ai_tokens", appSec, nil, "", stdResponses("200", "#/components/schemas/APITokenList", "401", "403", "404", "500", "503")},
		{"POST", "/api/app/v1/ai/tokens", "client_ai_create_token", appSec, appWrite, "#/components/schemas/CreateAPIToken", stdResponses("201", "#/components/schemas/CreatedAPIToken", "401", "403", "404", "415", "422", "500", "503")},
		{"DELETE", "/api/app/v1/ai/tokens/{token_id}", "client_ai_delete_token", appSec, append([]openAPIParam{pathParam("token_id")}, appWrite...), "", stdResponses("204", "", "401", "403", "404", "500", "503")},
		{"GET", "/api/app/v1/ai/revisions", "client_ai_revisions", appSec, []openAPIParam{queryParam("before", "integer", "")}, "", stdResponses("200", "#/components/schemas/NoteRevisionList", "401", "403", "404", "422", "500", "503")},
		{"POST", "/api/app/v1/ai/revisions/rollback", "client_ai_rollback", appSec, appWrite, "#/components/schemas/RollbackNotesRequest", stdResponses("200", "#/components/schemas/RollbackNotesResult", "401", "403", "404", "415", "422", "500", "503")},
		{"DELETE", "/api/app/v1/trash", "client_empty_trash", appSec, appWrite, "", stdResponses("204", "", "401", "403", "404", "500", "503")},
		{"DELETE", "/api/app/v1/trash/{memo_id}", "client_purge_note", appSec, trashWrite, "", stdResponses("204", "", "401", "403", "404", "500", "503")},
		{"POST", "/api/app/v1/trash/{memo_id}/restore", "client_restore_note", appSec, trashWrite, "", stdResponses("204", "", "401", "403", "404", "500", "503")},
		{"GET", "/api/app/v1/session", "client_session", appSec, nil, "", stdResponses("200", "#/components/schemas/ClientSession", "401", "403", "404", "409", "415", "422", "429", "500", "503")},
		{"DELETE", "/api/app/v1/session", "client_logout", appSec, []openAPIParam{headerParam("Origin", true), headerParam("X-CSRF-Token", true)}, "", stdResponses("204", "", "401", "403", "404", "409", "415", "422", "429", "500", "503")},
		{"POST", "/api/app/v1/telemetry", "client_telemetry_batch", appSec, []openAPIParam{headerParam("X-CSRF-Token", true)}, "/telemetry/schema-v1.json", map[string]any{
			"204": descResp("Batch processed"), "401": descResp("401"), "403": descResp("403"), "415": descResp("415"), "422": descResp("422"),
		}},
		{"GET", "/api/app/v1/capabilities", "client_capabilities", publicSec, nil, "", stdResponses("200", "#/components/schemas/ClientCapabilities", "401", "403", "404", "409", "415", "422", "429", "500", "503")},
		{"GET", "/api/app/v1/sync/notes", "client_sync_notes", appSec, []openAPIParam{
			queryParam("cursor", "string", ""), queryParam("limit", "integer", "50"),
		}, "", stdResponses("200", "#/components/schemas/SyncNotesResponse", "401", "403", "405", "422", "500", "503")},
		{"GET", "/api/app/v1/notes", "client_notes", appSec, []openAPIParam{
			queryParam("state", "string", "NORMAL"), queryParam("page_size", "integer", "20"), queryParam("page_token", "string", ""),
			queryParam("order", "string", "created_desc"), queryParam("query", "string", ""), queryParam("tag", "string", ""), queryParam("date", "string", ""),
		}, "", stdResponses("200", "#/components/schemas/ClientNotePage", "401", "403", "404", "409", "415", "422", "429", "500", "503")},
		{"POST", "/api/app/v1/attachments", "client_upload_attachment", appSec, append(appWrite, uploadFilename), "attachment-multipart", stdResponses("201", "#/components/schemas/UploadedAttachment", "401", "403", "413", "415", "422", "500", "503")},
		{"POST", "/api/app/v1/notes", "client_create_note", appSec, []openAPIParam{
			headerParam("Origin", true), headerParam("X-CSRF-Token", true), headerParam("Idempotency-Key", true),
		}, "#/components/schemas/ClientCreateNote", noteWriteResponses([]string{"200", "201"}, "#/components/schemas/ClientNote", "401", "403", "404", "409", "413", "415", "422", "429", "500", "503")},
		{"GET", "/api/app/v1/notes/{memo_id}", "client_get_note", appSec, []openAPIParam{pathParam("memo_id")}, "", stdResponses("200", "#/components/schemas/ClientNote", "401", "403", "404", "409", "415", "422", "429", "500", "503")},
		{"PATCH", "/api/app/v1/notes/{memo_id}", "client_update_note", appSec, []openAPIParam{
			pathParam("memo_id"), headerParam("Origin", true), headerParam("X-CSRF-Token", true), headerParam("Idempotency-Key", true),
		}, "#/components/schemas/ClientUpdateNote", stdResponses("200", "#/components/schemas/ClientNote", "401", "403", "404", "409", "413", "415", "422", "429", "500", "503")},
		{"DELETE", "/api/app/v1/notes/{memo_id}", "client_delete_note", appSec, []openAPIParam{
			pathParam("memo_id"), headerParam("Origin", true), headerParam("X-CSRF-Token", true),
		}, "#/components/schemas/ClientDeleteNote", stdResponses("204", "", "401", "403", "404", "409", "415", "422", "429", "500", "503")},
		{"GET", "/api/app/v1/notes/{memo_id}/attachments/{attachment_id}/content", "client_get_attachment", appSec, []openAPIParam{
			pathParam("memo_id"), pathParam("attachment_id"), headerParam("Range", false),
		}, "", map[string]any{
			"200": schemaResp("OK", "application/octet-stream", map[string]any{"type": "string", "format": "binary"}),
			"206": schemaResp("Partial Content", "application/octet-stream", map[string]any{"type": "string", "format": "binary"}),
			"401": jsonResp("401", "#/components/schemas/ErrorResponse"), "403": jsonResp("403", "#/components/schemas/ErrorResponse"),
			"404": jsonResp("404", "#/components/schemas/ErrorResponse"), "409": jsonResp("409", "#/components/schemas/ErrorResponse"),
			"416": descResp("Range Not Satisfiable"),
			"422": jsonResp("422", "#/components/schemas/ErrorResponse"), "503": jsonResp("503", "#/components/schemas/ErrorResponse"),
		}},
		{"HEAD", "/api/app/v1/notes/{memo_id}/attachments/{attachment_id}/content", "client_head_attachment", appSec, []openAPIParam{
			pathParam("memo_id"), pathParam("attachment_id"), headerParam("Range", false),
		}, "", map[string]any{
			"200": descResp("OK"), "206": descResp("Partial Content"),
			"401": jsonResp("401", "#/components/schemas/ErrorResponse"), "403": jsonResp("403", "#/components/schemas/ErrorResponse"),
			"404": jsonResp("404", "#/components/schemas/ErrorResponse"), "409": jsonResp("409", "#/components/schemas/ErrorResponse"),
			"416": descResp("Range Not Satisfiable"),
			"422": jsonResp("422", "#/components/schemas/ErrorResponse"), "503": jsonResp("503", "#/components/schemas/ErrorResponse"),
		}},
		{"GET", "/api/app/v1/tags", "client_tags", appSec, []openAPIParam{queryParam("state", "string", "NORMAL")}, "", stdResponses("200", "#/components/schemas/ClientTags", "401", "403", "404", "409", "415", "422", "429", "500", "503")},
		{"GET", "/api/app/v1/calendar", "client_calendar", appSec, []openAPIParam{queryParam("state", "string", "NORMAL"), {Name: "month", In: "query", Required: true, Schema: map[string]any{"type": "string"}}}, "", stdResponses("200", "#/components/schemas/ClientCalendar", "401", "403", "404", "409", "415", "422", "429", "500", "503")},
		{"GET", "/api/app/v1/admin/notifications", "client_list_notifications", appSec, []openAPIParam{queryParam("kind", "string", ""), queryParam("status", "string", "")}, "", stdResponses("200", "#/components/schemas/NotificationList", "401", "403", "404", "409", "422", "500", "503")},
		{"GET", "/api/app/v1/admin/notifications/{notification_id}", "client_get_notification", appSec, []openAPIParam{pathParam("notification_id")}, "", stdResponses("200", "#/components/schemas/NotificationDetail", "401", "403", "404", "409", "422", "500", "503")},
		{"POST", "/api/app/v1/admin/notifications/{notification_id}/retry", "client_retry_notification", appSec, []openAPIParam{
			pathParam("notification_id"), headerParam("Origin", true), headerParam("X-CSRF-Token", true),
		}, "#/components/schemas/EmptyRequest", stdResponses("200", "#/components/schemas/NotificationDetail", "401", "403", "404", "409", "422", "500", "503")},
		{"GET", lanStatusPath, "desktop_lan_status", appSec, nil, "", stdResponses("200", "#/components/schemas/DesktopLANStatus", "401", "403", "404", "500")},
		{"PATCH", lanStatusPath, "desktop_configure_lan", appSec, appWrite, "#/components/schemas/DesktopLANUpdate", stdResponses("200", "#/components/schemas/DesktopLANStatus", "401", "403", "404", "415", "422", "503")},
		{"POST", lanPairingPath, "desktop_create_pairing", appSec, appWrite, "", stdResponses("200", "#/components/schemas/LANPairing", "401", "403", "404", "503")},
		{"DELETE", lanPairingPath, "desktop_revoke_pairings", appSec, appWrite, "", stdResponses("204", "", "401", "403", "404", "500")},
		{"POST", lanCertificatePath, "desktop_reset_lan_certificate", appSec, appWrite, "", stdResponses("200", "#/components/schemas/DesktopLANStatus", "401", "403", "404", "503")},
		{"POST", lanExchangePath, "lan_exchange_pairing", nil, []openAPIParam{headerParam("Origin", true)}, "#/components/schemas/LANExchangeRequest", stdResponses("200", "#/components/schemas/ClientSession", "401", "403", "404", "405", "415", "422", "429", "503")},
		{"GET", "/api/app/v1/settings", "client_get_settings", appSec, nil, "", stdResponses("200", "#/components/schemas/SettingsView", "401", "403", "404", "405", "422", "500", "503")},
		{"PATCH", "/api/app/v1/settings", "client_update_settings", appSec, []openAPIParam{headerParam("Origin", true), headerParam("X-CSRF-Token", true)}, "#/components/schemas/SettingsUpdate", stdResponses("200", "#/components/schemas/SettingsView", "401", "403", "404", "405", "409", "415", "422", "500", "503")},
		{"GET", "/api/app/v1/models", "client_models_status", appSec, nil, "", stdResponses("200", "#/components/schemas/ClientModels", "401", "403", "404", "405", "422", "500", "503")},
		{"POST", "/api/app/v1/models/embedding/check", "client_models_embedding", appSec, []openAPIParam{headerParam("Origin", true), headerParam("X-CSRF-Token", true)}, "#/components/schemas/ClientModelCheckRequest", stdResponses("200", "#/components/schemas/ClientModelCheck", "401", "403", "404", "405", "409", "415", "422", "500", "503")},
		{"POST", "/api/app/v1/channels/check", "client_channel_check", appSec, []openAPIParam{headerParam("Origin", true), headerParam("X-CSRF-Token", true)}, "#/components/schemas/ClientChannelCheckRequest", stdResponses("200", "#/components/schemas/ClientModelCheck", "401", "403", "404", "405", "409", "415", "422", "500", "503")},
		{"GET", "/api/app/v1/reviews/daily", "client_daily_review", appSec, nil, "", stdResponses("200", "#/components/schemas/ClientReviewBatch", "401", "403", "404", "405", "409", "413", "415", "422", "500", "503")},
		{"POST", "/api/app/v1/walks/start", "client_walk_start", appSec, []openAPIParam{headerParam("X-CSRF-Token", true)}, "#/components/schemas/ClientWalkStart", stdResponses("200", "#/components/schemas/ClientWalkResponse", "401", "403", "404", "405", "409", "413", "415", "422", "500", "503")},
		{"POST", "/api/app/v1/walks/next", "client_walk_next", appSec, []openAPIParam{headerParam("X-CSRF-Token", true)}, "#/components/schemas/ClientWalkNext", stdResponses("200", "#/components/schemas/ClientWalkResponse", "401", "403", "404", "405", "409", "413", "415", "422", "500", "503")},
		{"GET", "/api/app/v1/map", "client_cognitive_map", appSec, nil, "", stdResponses("200", "#/components/schemas/MapResponse", "401", "403", "404", "405", "422", "500", "503")},
		{"POST", "/api/app/v1/search", "client_search", appSec, []openAPIParam{headerParam("X-CSRF-Token", true)}, "#/components/schemas/ClientSearchRequest", stdResponses("200", "#/components/schemas/ClientSearchPage", "401", "403", "405", "409", "413", "422", "503")},
		{"POST", "/api/app/v1/map/rebuild", "client_rebuild_bough", appSec, []openAPIParam{headerParam("Origin", true), headerParam("X-CSRF-Token", true)}, "", map[string]any{
			"202": mapRebuildOK,
			"401": jsonResp("401", "#/components/schemas/ErrorResponse"), "403": jsonResp("403", "#/components/schemas/ErrorResponse"),
			"405": jsonResp("405", "#/components/schemas/ErrorResponse"), "409": jsonResp("409", "#/components/schemas/ErrorResponse"),
			"422": jsonResp("422", "#/components/schemas/ErrorResponse"), "503": jsonResp("503", "#/components/schemas/ErrorResponse"),
		}},
	}

	paths := map[string]map[string]any{}
	for _, op := range ops {
		method := map[string]any{
			"operationId": op.OperationID,
		}
		if op.Security != nil {
			method["security"] = op.Security
		}
		if len(op.Parameters) > 0 {
			params := make([]map[string]any, 0, len(op.Parameters))
			for _, p := range op.Parameters {
				item := map[string]any{"name": p.Name, "in": p.In, "required": p.Required, "schema": p.Schema}
				if p.Description != "" {
					item["description"] = p.Description
				}
				params = append(params, item)
			}
			method["parameters"] = params
		}
		if op.RequestRef != "" {
			var schema map[string]any
			media := "application/json"
			if op.RequestRef == "archive" {
				schema = map[string]any{"type": "string", "format": "binary"}
				media = "application/octet-stream"
			} else if op.RequestRef == "attachment-multipart" {
				schema = map[string]any{"type": "object", "required": []string{"file"}, "properties": map[string]any{
					"file": map[string]any{"type": "string", "format": "binary"},
				}}
				media = "multipart/form-data"
			} else if op.RequestRef == "oauth-token-form" {
				schema = map[string]any{
					"type":     "object",
					"required": []string{"grant_type", "client_id"},
					"properties": map[string]any{
						"grant_type":    map[string]any{"type": "string", "enum": []string{"authorization_code", "refresh_token"}},
						"client_id":     map[string]any{"type": "string"},
						"code":          map[string]any{"type": "string"},
						"code_verifier": map[string]any{"type": "string"},
						"redirect_uri":  map[string]any{"type": "string"},
						"resource":      map[string]any{"type": "string"},
						"refresh_token": map[string]any{"type": "string"},
						"scope":         map[string]any{"type": "string"},
					},
				}
				media = "application/x-www-form-urlencoded"
			} else if op.RequestRef == "object" {
				schema = map[string]any{"type": "object"}
			} else {
				schema = map[string]any{"$ref": op.RequestRef}
			}
			method["requestBody"] = map[string]any{
				"required": true,
				"content":  map[string]any{media: map[string]any{"schema": schema}},
			}
		}
		method["responses"] = op.Responses
		if paths[op.Path] == nil {
			paths[op.Path] = map[string]any{}
		}
		paths[op.Path][lowerASCII(op.Method)] = method
	}

	doc := map[string]any{
		"openapi": "3.1.0",
		"info": map[string]any{
			"title":   "Moerise API",
			"version": Version,
		},
		"paths": paths,
		"components": map[string]any{
			"securitySchemes": map[string]any{
				"HTTPBearer": map[string]any{
					"type":   "http",
					"scheme": "bearer",
				},
				"BrowserSession": map[string]any{
					"type": "apiKey",
					"in":   "cookie",
					"name": "__Host-moerise_session",
				},
				"LocalBrowserSession": map[string]any{
					"type": "apiKey",
					"in":   "cookie",
					"name": "moerise_local_session",
				},
			},
			"schemas": buildOpenAPISchemas(),
		},
	}
	data, err := json.Marshal(doc)
	if err != nil {
		panic(err)
	}
	return data
}

func lowerASCII(value string) string {
	b := []byte(value)
	for i, c := range b {
		if c >= 'A' && c <= 'Z' {
			b[i] = c + ('a' - 'A')
		}
	}
	return string(b)
}
