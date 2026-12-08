package moerise

import (
	"context"
	"regexp"
	"slices"
	"strings"

	"github.com/yuin/goldmark"
	"github.com/yuin/goldmark/ast"
	"github.com/yuin/goldmark/extension"
	"github.com/yuin/goldmark/parser"
	"github.com/yuin/goldmark/text"
	"github.com/yuin/goldmark/util"
)

type UpdateNote struct {
	Content             *string                 `json:"content,omitempty"`
	State               string                  `json:"state,omitempty"`
	Pinned              *bool                   `json:"pinned,omitempty"`
	SourceHash          string                  `json:"source_hash"`
	Attachments         *[]CreateAttachment     `json:"attachments,omitempty"`
	UploadedAttachments []UploadedAttachmentRef `json:"uploaded_attachments,omitempty"`
	RemoveAttachments   []string                `json:"remove_attachments,omitempty"`
}

func sourceChanged() error {
	return failure("SOURCE_CHANGED", "Source memo changed; reload the note before writing", 409, true)
}

func validSourceHash(hash string) bool {
	return len(hash) == 64 && strings.IndexFunc(hash, func(r rune) bool {
		return !(r >= '0' && r <= '9' || r >= 'a' && r <= 'f')
	}) == -1
}

func validateUpdate(input UpdateNote) ([]CreateAttachment, error) {
	files := []CreateAttachment{}
	if input.Attachments != nil {
		files = *input.Attachments
	}
	if !validSourceHash(input.SourceHash) ||
		(input.State != "" && input.State != "NORMAL" && input.State != "ARCHIVED") ||
		(input.Attachments != nil && input.UploadedAttachments != nil) {
		return nil, failure("INVALID_ARGUMENT", "Invalid content, state, source_hash or attachments", 422, false)
	}
	if err := validateAttachments(files); err != nil {
		return nil, err
	}
	if input.Content == nil && input.State == "" && input.Pinned == nil && len(files) == 0 && len(input.UploadedAttachments) == 0 && len(input.RemoveAttachments) == 0 {
		return nil, failure("INVALID_ARGUMENT", "No note changes supplied", 422, false)
	}
	seen := map[string]bool{}
	for _, name := range input.RemoveAttachments {
		if !attachmentPattern.MatchString(name) || seen[name] {
			return nil, failure("INVALID_ARGUMENT", "Invalid or duplicate attachment to remove", 422, false)
		}
		seen[name] = true
	}
	return files, nil
}

func validateUpdateParent(memo *Memo, input UpdateNote, addCount int) error {
	for _, name := range input.RemoveAttachments {
		if !hasAttachment(memo, name) {
			return failure("INVALID_ARGUMENT", "The attachment to remove must belong to this memo", 422, false)
		}
	}
	count := len(memo.Attachments) - len(input.RemoveAttachments) + addCount
	content := memo.Content
	if input.Content != nil {
		content = *input.Content
	}
	if strings.TrimSpace(content) == "" && count == 0 {
		return failure("INVALID_ARGUMENT", "A note requires content or attachments", 422, false)
	}
	return nil
}

func hasAttachment(memo *Memo, name string) bool {
	return slices.ContainsFunc(memo.Attachments, func(raw map[string]any) bool { return raw["name"] == name })
}

func attachmentReferenced() error {
	return failure("ATTACHMENT_REFERENCED",
		"Remove the native attachment image reference from the memo content before deleting the attachment", 422, false)
}

func attachmentDeleteRejected() error {
	return failure("ATTACHMENT_DELETE_REJECTED", "Check the managed attachment reference in the note", 422, false)
}

// 与 Memos 0.31 使用同版 Goldmark，只检查图片节点；普通链接与代码不构成附件引用。
func attachmentImageDestinations(content string) ([]string, error) {
	const domain = `(?:[\p{L}\p{N}_-]+\.)*[\p{L}\p{N}-]+\.[\p{L}\p{N}-]+`
	linkify := extension.NewLinkifyParser(
		extension.WithLinkifyAllowedProtocols([]string{"http:", "https:"}),
		extension.WithLinkifyURLRegexp(regexp.MustCompile(`^https?://`+domain+`[^<\x09-\x0d\p{Z}]*`)),
		extension.WithLinkifyWWWRegexp(regexp.MustCompile(`^www\.`+domain+`[^<\x09-\x0d\p{Z}]*`)),
		extension.WithLinkifyEmailRegexp(regexp.MustCompile(`a^`)),
	)
	md := goldmark.New(
		goldmark.WithExtensions(extension.Table, extension.Strikethrough, extension.TaskList),
		goldmark.WithParserOptions(parser.WithInlineParsers(util.Prioritized(linkify, 999))),
	)
	source := []byte(content)
	root := md.Parser().Parse(text.NewReader(source))
	// Memos 将裸目标中括号未闭合的引用定义当作普通文本。
	var masked []byte
	_ = ast.Walk(root, func(node ast.Node, entering bool) (ast.WalkStatus, error) {
		definition, ok := node.(*ast.LinkReferenceDefinition)
		if !entering || !ok {
			return ast.WalkContinue, nil
		}
		depth := 0
		for i := 0; i < len(definition.Destination); i++ {
			switch definition.Destination[i] {
			case '\\':
				if i+1 < len(definition.Destination) && util.IsPunct(definition.Destination[i+1]) {
					i++
				}
			case '(':
				depth++
			case ')':
				depth--
			}
		}
		if depth <= 0 {
			return ast.WalkContinue, nil
		}
		reader := text.NewBlockReader(source, definition.Lines())
		reader.SkipSpaces()
		if reader.Peek() != '[' {
			return ast.WalkContinue, nil
		}
		reader.Advance(1)
		if _, found := reader.FindClosure('[', ']', text.FindClosureOptions{Nesting: false, Newline: true, Advance: true}); !found || reader.Peek() != ':' {
			return ast.WalkContinue, nil
		}
		_, position := reader.Position()
		colon := position.Start
		reader.Advance(1)
		reader.SkipSpaces()
		if colon >= 0 && colon < len(source) && source[colon] == ':' && reader.Peek() != '<' {
			if masked == nil {
				masked = slices.Clone(source)
			}
			masked[colon] = ';'
		}
		return ast.WalkContinue, nil
	})
	if masked != nil {
		root = md.Parser().Parse(text.NewReader(masked))
	}
	destinations := []string{}
	err := ast.Walk(root, func(node ast.Node, entering bool) (ast.WalkStatus, error) {
		if !entering {
			return ast.WalkContinue, nil
		}
		switch node := node.(type) {
		case *ast.Image:
			destinations = append(destinations, string(node.Destination))
		case *ast.RawHTML:
			if strings.Contains(string(node.Segments.Value(source)), "/file/attachments/") {
				return ast.WalkStop, attachmentDeleteRejected()
			}
		case *ast.HTMLBlock:
			raw := string(node.Lines().Value(source))
			if node.HasClosure() {
				raw += string(node.ClosureLine.Value(source))
			}
			if strings.Contains(raw, "/file/attachments/") {
				return ast.WalkStop, attachmentDeleteRejected()
			}
		}
		return ast.WalkContinue, nil
	})
	return destinations, err
}

func (s *NoteService) Update(ctx context.Context, name, key string, input UpdateNote) (Note, error) {
	if !memoPattern.MatchString(name) {
		return Note{}, failure("INVALID_RESOURCE", "Invalid memo resource name", 422, false)
	}
	if !idempotencyPattern.MatchString(key) {
		return Note{}, failure("INVALID_ARGUMENT", "A valid Idempotency-Key header is required", 422, false)
	}
	files, err := validateUpdate(input)
	if err != nil {
		return Note{}, err
	}
	return s.updateNative(ctx, name, key, input, files)
}

func (s *NoteService) Delete(ctx context.Context, name, sourceHash string) error {
	if !memoPattern.MatchString(name) {
		return failure("INVALID_RESOURCE", "Invalid note resource name", 422, false)
	}
	if !validSourceHash(sourceHash) {
		return failure("INVALID_ARGUMENT", "A valid source_hash is required", 422, false)
	}
	return s.Store.changeDeletedState(ctx, name, sourceHash, false)
}
