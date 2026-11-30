package moerise

import (
	"bytes"
	"context"
	"mime"
	"net/url"
	"path"
	"path/filepath"
	"slices"
	"strings"

	"github.com/yuin/goldmark"
	"github.com/yuin/goldmark/ast"
	"github.com/yuin/goldmark/extension"
	"github.com/yuin/goldmark/parser"
	"github.com/yuin/goldmark/text"
	"github.com/yuin/goldmark/util"
)

type transferLinkParser struct {
	parser.InlineParser
	record func(int, []byte, bool)
}

func (p transferLinkParser) Parse(parent ast.Node, reader text.Reader, ctx parser.Context) ast.Node {
	line, start := reader.Position()
	node := p.InlineParser.Parse(parent, reader, ctx)
	var destination []byte
	var reference *ast.ReferenceLink
	switch link := node.(type) {
	case *ast.Image:
		destination, reference = link.Destination, link.Reference
	case *ast.Link:
		destination, reference = link.Destination, link.Reference
	}
	if len(destination) > 0 && reference == nil {
		endLine, end := reader.Position()
		reader.SetPosition(line, start)
		reader.Advance(2)
		_, image := node.(*ast.Image)
		p.record(transferDestinationOffset(reader, destination), destination, image)
		reader.SetPosition(endLine, end)
	}
	return node
}

func transferDestinationOffset(reader text.Reader, destination []byte) int {
	reader.SkipSpaces()
	if reader.Peek() == '<' {
		reader.Advance(1)
	}
	line, position := reader.PeekLine()
	if bytes.HasPrefix(line, destination) {
		return position.Start
	}
	return -1
}

func rewriteTransferLinks(content string, replace func(string, bool) string) string {
	type edit struct {
		offset, length int
		value          string
	}
	var edits []edit
	record := func(offset int, destination []byte, image bool) {
		if offset >= 0 && len(destination) > 0 {
			if value := replace(string(destination), image); value != "" && value != string(destination) {
				edits = append(edits, edit{offset, len(destination), value})
			}
		}
	}
	inline := parser.DefaultInlineParsers()
	inline[1] = util.Prioritized(transferLinkParser{parser.NewLinkParser(), record}, 200)
	markdown := goldmark.New(goldmark.WithParser(parser.NewParser(
		parser.WithBlockParsers(parser.DefaultBlockParsers()...),
		parser.WithInlineParsers(inline...),
		parser.WithParagraphTransformers(parser.DefaultParagraphTransformers()...),
	)), goldmark.WithExtensions(extension.Table, extension.Strikethrough, extension.TaskList))
	source := []byte(content)
	document := markdown.Parser().Parse(text.NewReader(source))
	_ = ast.Walk(document, func(node ast.Node, entering bool) (ast.WalkStatus, error) {
		definition, ok := node.(*ast.LinkReferenceDefinition)
		if entering && ok {
			reader := text.NewBlockReader(source, definition.Lines())
			reader.SkipSpaces()
			reader.Advance(1)
			if _, found := reader.FindClosure('[', ']', text.FindClosureOptions{Newline: true, Advance: true}); found && reader.Peek() == ':' {
				reader.Advance(1)
				record(transferDestinationOffset(reader, definition.Destination), definition.Destination, false)
			}
		}
		return ast.WalkContinue, nil
	})
	if len(edits) == 0 {
		return content
	}
	slices.SortFunc(edits, func(first, second edit) int { return first.offset - second.offset })
	var result strings.Builder
	offset := 0
	for _, edit := range edits {
		result.WriteString(content[offset:edit.offset])
		result.WriteString(edit.value)
		offset = edit.offset + edit.length
	}
	result.WriteString(content[offset:])
	return result.String()
}

type transferOrigins struct {
	core, legacy, legacyBinding *url.URL
}

func readTransferOrigins(ctx context.Context, db importQuery, instance, core string) (transferOrigins, error) {
	var legacy, binding string
	if err := db.QueryRowContext(ctx, `SELECT coalesce(i.migrated_from_url,''),b.base_url FROM instance_state i
		JOIN bindings b USING(instance_id) WHERE i.instance_id=?`, instance).Scan(&legacy, &binding); err != nil {
		return transferOrigins{}, err
	}
	coreURL, _ := url.Parse(core)
	legacyURL, _ := url.Parse(legacy)
	bindingURL, _ := url.Parse(binding)
	return transferOrigins{coreURL, legacyURL, bindingURL}, nil
}

func (origins transferOrigins) target(raw string) (note, attachment string) {
	link, err := url.Parse(raw)
	if err != nil || link.User != nil {
		return "", ""
	}
	legacyOnly := false
	if link.Host != "" || link.Scheme != "" {
		if link.Host == "" || (link.Scheme != "https" && link.Scheme != "http") {
			return "", ""
		}
		if origins.core == nil || !sameURLOrigin(link, origins.core) {
			if (origins.legacy == nil || !sameURLOrigin(link, origins.legacy)) &&
				(origins.legacyBinding == nil || !sameURLOrigin(link, origins.legacyBinding)) {
				return "", ""
			}
			legacyOnly = true
		}
	}
	parts := strings.Split(link.Path, "/")
	if len(parts) == 3 && parts[0] == "" && (parts[1] == "memos" || !legacyOnly && parts[1] == "notes") {
		note = "memos/" + parts[2]
	} else if !legacyOnly && len(parts) == 9 && strings.HasPrefix(link.Path, "/api/app/v1/notes/") && parts[6] == "attachments" && parts[8] == "content" {
		note, attachment = "memos/"+parts[5], "attachments/"+parts[7]
	} else if len(parts) >= 4 && len(parts) <= 5 && strings.HasPrefix(link.Path, "/file/attachments/") {
		attachment = "attachments/" + parts[3]
	}
	return note, attachment
}

func transferRelativeLink(from, to string) string {
	relative, _ := filepath.Rel(filepath.FromSlash(path.Dir(from)), filepath.FromSlash(to))
	relative = (&url.URL{Path: filepath.ToSlash(relative)}).EscapedPath()
	return strings.NewReplacer("(", "%28", ")", "%29").Replace(relative)
}

func zipRelativeTarget(from, raw string) string {
	raw = string(util.UnescapePunctuations([]byte(raw)))
	link, err := url.Parse(raw)
	if err != nil || link.Scheme != "" || link.Host != "" || link.Path == "" || strings.HasPrefix(link.Path, "/") ||
		strings.ContainsAny(link.Path, "\\:\x00") {
		return ""
	}
	return path.Clean(path.Join(path.Dir(from), link.Path))
}

func (p *importPackage) addReferencedFiles(member string, item *importNote) {
	if p.format != "markdown-zip" && p.format != "flomo" {
		return
	}
	registered := map[string]bool{}
	for _, file := range item.files {
		registered[path.Clean(path.Join(path.Dir(member), file.Path))] = true
	}
	rewriteTransferLinks(item.note.Content, func(raw string, image bool) string {
		target := zipRelativeTarget(member, raw)
		entry := p.entries[target]
		kind := mime.TypeByExtension(strings.ToLower(path.Ext(target)))
		if entry == nil || registered[target] || !safeAttachmentFilename(path.Base(target)) ||
			(!image && !strings.HasPrefix(kind, "image/")) {
			return ""
		}
		relative, _ := filepath.Rel(filepath.FromSlash(path.Dir(member)), filepath.FromSlash(target))
		name := "attachments/" + hashBytes(canonicalJSON([]string{item.note.Name, target}))[:32]
		item.files = append(item.files, transferFile{Name: name, Path: filepath.ToSlash(relative),
			Filename: path.Base(target), MediaType: kind, Size: int64(entry.UncompressedSize64)})
		registered[target] = true
		return ""
	})
}

func importedAttachmentLink(note, attachment string) string {
	return "/api/app/v1/notes/" + path.Base(note) + "/attachments/" + path.Base(attachment) + "/content"
}

func remapTransferRelations(relations []map[string]any, names map[string]string) {
	remap := func(value string) string {
		full := value
		if !strings.Contains(full, "/") {
			full = "memos/" + full
		}
		if mapped := names[full]; mapped != "" {
			if full != value {
				return path.Base(mapped)
			}
			return mapped
		}
		return value
	}
	for _, relation := range relations {
		for _, field := range []string{"memo", "relatedMemo", "related_memo"} {
			switch target := relation[field].(type) {
			case string:
				relation[field] = remap(target)
			case map[string]any:
				for _, key := range []string{"name", "uid"} {
					if value, ok := target[key].(string); ok {
						target[key] = remap(value)
					}
				}
			}
		}
	}
}
