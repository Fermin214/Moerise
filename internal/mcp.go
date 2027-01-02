package moerise

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"slices"
	"time"

	"github.com/modelcontextprotocol/go-sdk/mcp"
)

type privateMCPResponse struct{ http.ResponseWriter }

func (w privateMCPResponse) Unwrap() http.ResponseWriter { return w.ResponseWriter }
func (w privateMCPResponse) WriteHeader(status int) {
	w.Header().Set("Cache-Control", "no-store")
	w.ResponseWriter.WriteHeader(status)
}
func (w privateMCPResponse) Write(data []byte) (int, error) {
	w.Header().Set("Cache-Control", "no-store")
	return w.ResponseWriter.Write(data)
}

type reviewBatchArgs struct {
	BatchID string `json:"batch_id" jsonschema:"Review batch UUID"`
}

type memoArgs struct {
	Name string `json:"name" jsonschema:"Memos resource name, such as memos/abc"`
}

type listTagsArgs struct {
	State           string `json:"state,omitempty" jsonschema:"NORMAL (default), ARCHIVED, or ALL; ALL requires include_archived"`
	IncludeArchived bool   `json:"include_archived,omitempty"`
	Limit           *int   `json:"limit,omitempty" jsonschema:"Maximum tags to return, default 200, range 1 to 1000"`
}

type listMemosArgs struct {
	State           string   `json:"state,omitempty" jsonschema:"NORMAL (default), ARCHIVED, or ALL; ALL requires include_archived"`
	IncludeArchived bool     `json:"include_archived,omitempty"`
	Tags            []string `json:"tags,omitempty" jsonschema:"Filter notes containing all listed tags (max 20); mutually exclusive with untagged"`
	Untagged        bool     `json:"untagged,omitempty" jsonschema:"Return only notes with no tags; mutually exclusive with tags"`
	From            string   `json:"from,omitempty" jsonschema:"First creation date, inclusive (YYYY-MM-DD UTC)"`
	Until           string   `json:"until,omitempty" jsonschema:"Last creation date boundary, exclusive (YYYY-MM-DD UTC)"`
	View            string   `json:"view,omitempty" jsonschema:"full (default) or compact (preview, length, truncated, attachment_count)"`
	PageSize        *int     `json:"page_size,omitempty" jsonschema:"Maximum notes per page, default 20, range 1 to 100"`
	PageToken       string   `json:"page_token,omitempty" jsonschema:"Opaque next_page_token from a previous notes page"`
}

func addDomainTool[I, O any](store *Store, server *mcp.Server, name, description string,
	call func(context.Context, I) (O, error)) {
	destructive := false
	addMCPTool(store, server, name, description, mcp.ToolAnnotations{ReadOnlyHint: true, IdempotentHint: true, DestructiveHint: &destructive}, call)
}

func addWriteTool[I, O any](store *Store, server *mcp.Server, name, description string, destructive bool, call func(context.Context, I) (O, error)) {
	addMCPTool(store, server, name, description, mcp.ToolAnnotations{IdempotentHint: !destructive, DestructiveHint: &destructive}, call)
}

func addMCPTool[I, O any](store *Store, server *mcp.Server, name, description string, hints mcp.ToolAnnotations,
	call func(context.Context, I) (O, error)) {
	mcp.AddTool(server, &mcp.Tool{Name: name, Description: description,
		Annotations: &hints},
		func(ctx context.Context, _ *mcp.CallToolRequest, args I) (*mcp.CallToolResult, any, error) {
			defer store.lockRuntime()()
			batch, err := call(store.runtimeReadContext(ctx), args)
			if err == nil {
				return nil, batch, nil
			}
			var service *ServiceError
			if !errors.As(err, &service) {
				service = &ServiceError{"INTERNAL", "Internal service error", 500, true}
			}
			body, _ := json.Marshal(map[string]any{"error": map[string]any{
				"code": service.Code, "message": service.Message, "retryable": service.Retryable,
			}})
			return &mcp.CallToolResult{IsError: true, Content: []mcp.Content{&mcp.TextContent{Text: string(body)}}}, nil, nil
		})
}

func (a *API) newMCPHandler() http.Handler {
	return mcp.NewStreamableHTTPHandler(func(request *http.Request) *mcp.Server {
		access := requestAccess(request.Context())
		if access.ID == "" {
			return nil
		}
		server := mcp.NewServer(&mcp.Implementation{Name: "moerise", Version: Version}, nil)
		if slices.Contains(access.Scopes, "notes:read") {
			addDomainTool(a.Store, server, "get_memo", "读取指定本人笔记的最新全文与附件，不记录阅读。",
				func(ctx context.Context, args memoArgs) (Note, error) {
					return a.Notes.Get(ctx, args.Name)
				})
			addDomainTool(a.Store, server, "list_tags", "统计本人笔记的标签频次（按数量降序）、笔记总数与无标签篇数；整理或检索前优先调用以复用已有标签体系。",
				func(ctx context.Context, args listTagsArgs) (MCPTagSummary, error) {
					return a.Notes.ListMCPTags(ctx, args)
				})
			addDomainTool(a.Store, server, "list_memos", "分页读取本人笔记，支持按标签、无标签、创建日期区间筛选及 compact 轻量预览；遇到 truncated 为 true 且拿不准主题的长笔记请再调 get_memo 读全文。",
				func(ctx context.Context, args listMemosArgs) (mcpListPage, error) {
					return a.Notes.ListMCP(ctx, args)
				})
			addDomainTool(a.Store, server, "semantic_walk", "随机开始或在语义候选中随机前进；同次路径去重，不按标签或阅读历史加权，不记录阅读。",
				func(ctx context.Context, args WalkRequest) (WalkResponse, error) {
					result, err := a.Search.Walk(ctx, args)
					return result, walkError(err)
				})
			addDomainTool(a.Store, server, "get_related_memos", "从指定本人笔记寻找相关笔记，排除自身、合并重复片段并复查来源。",
				func(ctx context.Context, args RelatedRequest) (RelatedResponse, error) {
					var err error
					if args.State, err = machineNoteState(args.State, args.IncludeArchived); err != nil {
						return RelatedResponse{}, err
					}
					return a.Search.Related(ctx, args)
				})
			addDomainTool(a.Store, server, "semantic_search", "按中文关键词、语义与标签检索本人笔记，返回命中位置并复查来源。",
				func(ctx context.Context, args SearchRequest) (SearchResponse, error) {
					var err error
					if args.State, err = machineNoteState(args.State, args.IncludeArchived); err != nil {
						return SearchResponse{}, err
					}
					return a.Search.Search(ctx, args)
				})
			addDomainTool(a.Store, server, "note_timeline", "在时间桶内均匀抽样相关笔记，追踪主题演变。", a.Search.noteTimeline)
			addDomainTool(a.Store, server, "topic_brief", "汇总去重后的命中片段、代表笔记、共现标签及时间跨度。", a.Search.topicBrief)
			addDomainTool(a.Store, server, "related_clues", "沿高区分度标签寻找两跳相关笔记，排除自身与泛标签。", a.Search.relatedClues)
		}
		if slices.Contains(access.Scopes, "notes:create") {
			addWriteTool(a.Store, server, "create_note", "创建笔记，使用幂等键安全重试，可指定历史创建时间。", false,
				func(ctx context.Context, args createNoteArgs) (mcpNoteVersion, error) {
					return a.createMCPNote(ctx, access, args)
				})
		}
		if slices.Contains(access.Scopes, "notes:organize") {
			addWriteTool(a.Store, server, "organize_note", "仅调整单篇笔记的标签与归档状态，须提交当前 source_hash。", true,
				func(ctx context.Context, args organizeNoteArgs) (mcpNoteVersion, error) {
					return a.Store.organizeMCPNote(ctx, access, args)
				})
			destructive := true
			addMCPTool(a.Store, server, "batch_organize_notes",
				"一次批量整理 1–50 篇笔记的标签与归档状态；每条独立校验 source_hash、单条业务失败不影响其余，自动归为同一可回滚批次，须提供稳定 idempotency_key 并在失败项重读调整后改用新键。",
				mcp.ToolAnnotations{IdempotentHint: true, DestructiveHint: &destructive},
				func(ctx context.Context, args batchOrganizeNotesArgs) (batchOrganizeNotesResult, error) {
					return a.Store.batchOrganizeMCPNotes(ctx, access, args)
				})
		}
		if slices.Contains(access.Scopes, "notes:edit") {
			addWriteTool(a.Store, server, "edit_note", "替换笔记正文，保留附件与状态，须提交当前 source_hash。", true,
				func(ctx context.Context, args editNoteArgs) (mcpNoteVersion, error) {
					return a.Store.editMCPNote(ctx, access, args)
				})
		}
		if slices.Contains(access.Scopes, "reviews:read") {
			addDomainTool(a.Store, server, "get_review_batch", "读取已有回顾批次，复查来源原文与作者。",
				func(ctx context.Context, args reviewBatchArgs) (ReviewBatch, error) {
					return a.Reviews.Get(ctx, args.BatchID)
				})
			addDomainTool(a.Store, server, "read_daily_review", "读取已有当日回顾；尚未创建时返回 REVIEW_NOT_FOUND。",
				func(ctx context.Context, _ struct{}) (ReviewBatch, error) {
					return a.Reviews.ReadDaily(ctx, time.Now())
				})
		}
		return server
	}, &mcp.StreamableHTTPOptions{Stateless: true, JSONResponse: true, MaxRequestBodyBytes: maxNoteWriteJSON,
		DisableLocalhostProtection: true, CrossOriginProtection: http.NewCrossOriginProtection()})
}
