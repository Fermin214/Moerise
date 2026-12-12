package moerise

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"os"
	"path"
	"strconv"
	"strings"

	"golang.org/x/net/html"
)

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
		raw, err := readZipEntry(p.entries[member])
		if err != nil {
			return err
		}
		var record memosZipNote
		if err := json.Unmarshal(raw, &record); err != nil {
			return err
		}
		name := "memos/" + record.UID
		if !memoPattern.MatchString(name) || seen[name] || !strings.HasPrefix(record.ContentPath, "memos/") {
			return errors.New("invalid or duplicate Memos note ID or content path")
		}
		seen[name] = true
		data, err := readZipEntry(p.entries[record.ContentPath])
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
	occurrences := map[string]int{}
	for _, member := range documents {
		var content []byte
		var err error
		if member == "" {
			content, err = os.ReadFile(p.rawPath)
		} else {
			content, err = readZipEntry(p.entries[member])
		}
		if err != nil {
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
			var ID string
			for _, attr := range node.Attr {
				if attr.Key == "data-id" && memoPattern.MatchString("memos/"+attr.Val) {
					ID = "memos/" + attr.Val
				}
			}
			if ID == "" {
				base := "memos/" + hashBytes(canonicalJSON([]string{stamp, raw}))[:32]
				occurrences[base]++
				ID = base
				if ordinal := occurrences[base]; ordinal > 1 {
					ID += "-" + strconv.Itoa(ordinal)
				}
			}
			if seen[ID] {
				continue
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
