package moerise

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path"
	"strings"

	"golang.org/x/net/html"
)

const (
	maxMemosNoteMetadata = 1 << 20
	maxMemosNoteItems    = 2000
	maxFlomoHTMLTokens   = 200_000
	maxFlomoHTMLToken    = 1 << 20
)

var errFlomoStructure = errors.New("flomo HTML exceeds the 200000-token or attribute limit")

type memosZipManifest struct {
	Format        string `json:"format"`
	FormatVersion string `json:"formatVersion"`
	Scope         struct {
		User struct {
			Username string `json:"username"`
		} `json:"user"`
	} `json:"scope"`
	Counts *struct {
		Memos       int `json:"memos"`
		Attachments int `json:"attachments"`
	} `json:"counts"`
}

type memosZipNote struct {
	UID         string           `json:"uid"`
	Created     string           `json:"createTime"`
	Updated     string           `json:"updateTime"`
	State       string           `json:"state"`
	Visibility  string           `json:"visibility"`
	Pinned      bool             `json:"pinned"`
	ContentPath string           `json:"contentPath"`
	Tags        []string         `json:"tags"`
	Relations   []map[string]any `json:"relations"`
	Attachments []struct {
		UID         string `json:"uid"`
		Filename    string `json:"filename"`
		MediaType   string `json:"type"`
		Size        int64  `json:"size"`
		SHA256      string `json:"sha256"`
		Path        string `json:"path"`
		ExternalURL string `json:"externalLink"`
		Created     string `json:"createTime"`
	} `json:"attachments"`
}

func (p *importPackage) eachMemosNote(ctx context.Context, consume func(string, importNote) error) error {
	origin := "memos-zip:" + p.memos.Scope.User.Username
	noteCount, attachmentCount := 0, 0
	seen := map[string]bool{}
	for _, member := range p.paths {
		if err := ctx.Err(); err != nil {
			return err
		}
		if !strings.HasPrefix(member, "memos/") || !strings.HasSuffix(member, ".json") {
			continue
		}
		raw, err := readLimitedZipEntry(p.entries[member], maxMemosNoteMetadata)
		if err != nil {
			return err
		}
		var record memosZipNote
		envelope := struct {
			*memosZipNote
			Attachments json.RawMessage `json:"attachments"`
			Relations   json.RawMessage `json:"relations"`
		}{memosZipNote: &record}
		if err := json.Unmarshal(raw, &envelope); err != nil {
			return err
		}
		for _, field := range []struct {
			name   string
			raw    json.RawMessage
			target any
		}{
			{"attachments", envelope.Attachments, &record.Attachments},
			{"relations", envelope.Relations, &record.Relations},
		} {
			if err := decodeMemosNoteItems(field.raw, field.target); err != nil {
				return fmt.Errorf("%s: %s: %w", member, field.name, err)
			}
		}
		name := "memos/" + record.UID
		if !memoPattern.MatchString(name) || seen[name] || !strings.HasPrefix(record.ContentPath, "memos/") {
			return errors.New("invalid or duplicate Memos note ID or content path")
		}
		seen[name] = true
		data, err := readLimitedZipEntry(p.entries[record.ContentPath], maxTransferMarkdown)
		if err != nil {
			return err
		}
		created := transferTime(record.Created, "")
		if created == "" || (record.State != "NORMAL" && record.State != "ARCHIVED") {
			return errors.New("invalid Memos note date or state")
		}
		tags := record.Tags
		if tags == nil {
			tags = nativeTags(string(data))
		}
		relations := record.Relations
		if relations == nil {
			relations = []map[string]any{}
		}
		var extras map[string]json.RawMessage
		if err := json.Unmarshal(raw, &extras); err != nil {
			return err
		}
		delete(extras, "relations")
		state := storedNote{Memo: Memo{Name: name, Content: string(data), State: record.State, Visibility: "PRIVATE",
			Pinned: record.Pinned, CreateTime: created, UpdateTime: transferTime(record.Updated, created),
			Tags: tags, Relations: relations}, Extras: string(canonicalJSON(extras)), SourceKind: "import"}
		files := []transferFile{}
		for _, attachment := range record.Attachments {
			if attachment.Path == "" && attachment.ExternalURL != "" {
				p.addWarning("external_attachments")
				continue
			}
			if !strings.HasPrefix(attachment.Path, "attachments/") {
				return errors.New("invalid Memos attachment path")
			}
			attachmentCount++
			files = append(files, transferFile{"attachments/" + attachment.UID, "../" + attachment.Path,
				attachment.Filename, attachment.MediaType, attachment.Size, attachment.SHA256, attachment.Created})
		}
		noteCount++
		if err := consume(record.ContentPath, importNote{state, importSourceID{p.format, origin, name}, files}); err != nil {
			return err
		}
	}
	if p.memos.Counts != nil && (noteCount != p.memos.Counts.Memos || attachmentCount != p.memos.Counts.Attachments) {
		return errors.New("Memos archive counts do not match the manifest")
	}
	return nil
}

func decodeMemosNoteItems(raw json.RawMessage, target any) error {
	if len(raw) == 0 || bytes.Equal(raw, []byte("null")) {
		return nil
	}
	decoder := json.NewDecoder(bytes.NewReader(raw))
	if token, err := decoder.Token(); err != nil || token != json.Delim('[') {
		return errors.New("expected a JSON array")
	}
	var item json.RawMessage
	for count := 0; decoder.More(); count++ {
		if count >= maxMemosNoteItems {
			return errors.New("Memos note metadata contains more than 2000 items")
		}
		if err := decoder.Decode(&item); err != nil {
			return err
		}
	}
	return json.Unmarshal(raw, target)
}

func checkFlomoHTML(ctx context.Context, content []byte) error {
	if bytes.Count(content, []byte("<")) > maxFlomoHTMLTokens {
		return errFlomoStructure
	}
	if err := checkFlomoAttributes(ctx, content); err != nil {
		return err
	}
	tokenizer := html.NewTokenizer(bytes.NewReader(content))
	tokenizer.SetMaxBuf(maxFlomoHTMLToken + 1)
	for count := 0; ; count++ {
		if err := ctx.Err(); err != nil {
			return err
		}
		if tokenizer.Next() == html.ErrorToken {
			switch err := tokenizer.Err(); {
			case errors.Is(err, io.EOF):
				return nil
			case errors.Is(err, html.ErrBufferExceeded):
				return errors.New("flomo HTML contains a token larger than 1 MiB")
			default:
				return err
			}
		}
		if count >= maxFlomoHTMLTokens {
			return errFlomoStructure
		}
	}
}

func checkFlomoAttributes(ctx context.Context, content []byte) error {
	attributes := 0
	scanBudget := 2 * len(content)
	for remaining := content; len(remaining) > 1; remaining = remaining[1:] {
		if err := ctx.Err(); err != nil {
			return err
		}
		offset := bytes.IndexByte(remaining, '<')
		if offset < 0 || offset+1 == len(remaining) {
			return nil
		}
		remaining = remaining[offset:]
		first := remaining[1] | 0x20
		if first < 'a' || first > 'z' {
			continue
		}
		limit := min(len(remaining), maxFlomoHTMLToken+1, scanBudget+1)
		candidate := remaining[:limit]
		end := bytes.IndexAny(candidate[1:], "\t\n\f\r />")
		if end >= 0 && candidate[end+1] == '>' {
			scanBudget -= end + 2
		} else {
			tag := html.NewTokenizer(bytes.NewReader(candidate))
			if token := tag.Next(); token == html.StartTagToken || token == html.SelfClosingTagToken {
				_, more := tag.TagName()
				for more {
					_, _, more = tag.TagAttr()
					attributes++
					if attributes > maxFlomoHTMLTokens {
						return errFlomoStructure
					}
				}
			} else if limit < len(remaining) {
				return errFlomoStructure
			}
			scanBudget -= len(tag.Raw())
		}
		if scanBudget < 0 {
			return errFlomoStructure
		}
	}
	return nil
}

func (p *importPackage) eachFlomoNote(ctx context.Context, consume func(string, importNote) error) error {
	documents := []string{}
	for _, member := range p.paths {
		if strings.EqualFold(path.Ext(member), ".html") {
			documents = append(documents, member)
		}
	}
	if p.entries == nil {
		documents = append(documents, "")
	}
	seen := map[string]bool{}
	for _, member := range documents {
		var content []byte
		var err error
		if member == "" {
			input, openErr := os.Open(p.rawPath)
			if openErr != nil {
				return openErr
			}
			content, err = readTransferText(input, "flomo HTML", maxTransferHTML)
			_ = input.Close()
		} else {
			content, err = readLimitedZipEntry(p.entries[member], maxTransferHTML)
		}
		if err != nil {
			return err
		}
		if err := checkFlomoHTML(ctx, content); err != nil {
			return err
		}
		root, err := html.Parse(bytes.NewReader(content))
		if err != nil {
			return err
		}
		for node := range root.Descendants() {
			if err := ctx.Err(); err != nil {
				return err
			}
			if !htmlClass(node, "memo") {
				continue
			}
			var stamp, raw string
			var contentNode *html.Node
			for child := range node.Descendants() {
				switch {
				case htmlClass(child, "time"):
					stamp = strings.TrimSpace(flomoMarkdown(child))
				case htmlClass(child, "content"):
					contentNode = child
					raw = strings.TrimSpace(flomoMarkdown(child))
				}
			}
			for image := range node.Descendants() {
				if image.Type != html.ElementNode || image.Data != "img" {
					continue
				}
				parent := image.Parent
				for parent != node && parent != contentNode {
					parent = parent.Parent
				}
				if parent == node {
					raw = strings.TrimSpace(raw + flomoMarkdown(image))
				}
			}
			if raw == "" {
				continue
			}
			ID := "memos/" + hashBytes(canonicalJSON([]string{stamp, raw}))[:32]
			for _, attr := range node.Attr {
				if attr.Key == "data-id" && memoPattern.MatchString("memos/"+attr.Val) {
					ID = "memos/" + attr.Val
				}
			}
			if seen[ID] {
				continue
			}
			if len(seen) >= maxTransferEntries {
				return errors.New("flomo export contains more than 20000 unique notes")
			}
			seen[ID] = true
			created := transferTime(stamp, nativeNoteTime())
			note := storedNote{Memo: Memo{Name: ID, Content: raw,
				State: "NORMAL", Visibility: "PRIVATE", CreateTime: created, UpdateTime: created,
				Tags: nativeTags(raw), Relations: []map[string]any{}}, Extras: "{}", SourceKind: "import"}
			item := importNote{note, importSourceID{p.format, p.format, ID}, nil}
			p.addReferencedFiles(member, &item)
			if err := consume(member, item); err != nil {
				return err
			}
		}
	}
	if len(seen) == 0 {
		return errors.New("flomo export contains no notes")
	}
	return nil
}

func htmlClass(node *html.Node, class string) bool {
	for _, attr := range node.Attr {
		if attr.Key == "class" {
			for _, name := range strings.Fields(attr.Val) {
				if name == class {
					return true
				}
			}
		}
	}
	return false
}

func flomoMarkdown(root *html.Node) string {
	var result strings.Builder
	var write func(io.StringWriter, *html.Node)
	write = func(out io.StringWriter, node *html.Node) {
		switch node.Type {
		case html.TextNode:
			_, _ = out.WriteString(node.Data)
		case html.ElementNode:
			switch node.Data {
			case "script", "style", "iframe":
				return
			case "li":
				_, _ = out.WriteString("\n- ")
			case "img":
				for _, attr := range node.Attr {
					if attr.Key == "src" && (strings.HasPrefix(attr.Val, "https://") || zipRelativeTarget("", attr.Val) != "") &&
						!strings.ContainsAny(attr.Val, "<>\r\n") {
						_, _ = out.WriteString("\n![](<" + attr.Val + ">)\n")
					}
				}
			}
			for child := range node.ChildNodes() {
				write(out, child)
			}
			switch node.Data {
			case "p", "div":
				_, _ = out.WriteString("\n\n")
			case "br":
				_, _ = out.WriteString("\n")
			}
		}
	}
	write(&result, root)
	return result.String()
}
