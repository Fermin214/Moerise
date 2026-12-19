package moerise

import (
	"regexp"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"

	"github.com/yuin/goldmark"
	"github.com/yuin/goldmark/ast"
	"github.com/yuin/goldmark/extension"
	"github.com/yuin/goldmark/text"
)

const inlineTag = `[\p{L}\p{N}\p{M}\p{So}_+&\x{200D}-]+(?:/[\p{L}\p{N}\p{M}\p{So}_+&\x{200D}-]+)*`

var (
	nativeTagPattern = regexp.MustCompile(`#(` + inlineTag + `)`)
	wholeTagPattern  = regexp.MustCompile(`^` + inlineTag + `$`)
	bareURLPattern   = regexp.MustCompile(`(?i)(?:[a-z][a-z0-9+.-]*://|www\.)[^\s<>]+`)
	tagMarkdown      = goldmark.New(goldmark.WithExtensions(extension.Linkify))
)

type noteTagSpan struct {
	start, end int
	tag        string
}

func tagSeparator(char rune) bool {
	return char != '#' && char != '/' && char != '\\' && char != '_' &&
		(unicode.IsSpace(char) || unicode.IsPunct(char))
}

func tagLeftBoundary(char rune) bool {
	return tagSeparator(char) || unicode.In(char, unicode.Han)
}

func noteTagSpans(content string) []noteTagSpan {
	var result []noteTagSpan
	source := []byte(content)
	urls := bareURLPattern.FindAllStringIndex(content, -1)
	urlIndex := 0
	document := tagMarkdown.Parser().Parse(text.NewReader(source))
	_ = ast.Walk(document, func(node ast.Node, entering bool) (ast.WalkStatus, error) {
		if !entering {
			return ast.WalkContinue, nil
		}
		switch node.Kind() {
		case ast.KindCodeSpan, ast.KindCodeBlock, ast.KindFencedCodeBlock, ast.KindHTMLBlock,
			ast.KindRawHTML, ast.KindLink, ast.KindImage, ast.KindAutoLink:
			return ast.WalkSkipChildren, nil
		}
		literal, ok := node.(*ast.Text)
		if !ok {
			return ast.WalkContinue, nil
		}
		segment := literal.Segment
		previousEnd := -1
		for _, match := range nativeTagPattern.FindAllStringSubmatchIndex(content[segment.Start:segment.Stop], -1) {
			start, end := segment.Start+match[0], segment.Start+match[1]
			adjacent := start == previousEnd
			previousEnd = end
			left, _ := utf8.DecodeLastRuneInString(content[:start])
			right, _ := utf8.DecodeRuneInString(content[end:])
			if adjacent || (start != 0 && !tagLeftBoundary(left)) || (end != len(content) && !tagSeparator(right)) {
				continue
			}
			for urlIndex < len(urls) && urls[urlIndex][1] <= start {
				urlIndex++
			}
			if urlIndex < len(urls) && urls[urlIndex][0] <= start {
				continue
			}
			result = append(result, noteTagSpan{start, end, content[start+1 : end]})
		}
		return ast.WalkContinue, nil
	})
	return result
}

func nativeTags(content string) []string {
	return tagsFromSpans(noteTagSpans(content))
}

func tagsFromSpans(spans []noteTagSpan) []string {
	tags := []string{}
	for _, span := range spans {
		for cursor := 0; ; {
			index := strings.IndexByte(span.tag[cursor:], '/')
			end := len(span.tag)
			if index >= 0 {
				end = cursor + index
			}
			if tag := span.tag[:end]; !slices.Contains(tags, tag) {
				tags = append(tags, tag)
			}
			if index < 0 {
				break
			}
			cursor = end + 1
		}
	}
	return tags
}

func organizeTags(input []string) ([]string, bool) {
	if len(input) > 20 {
		return nil, false
	}
	tags := []string{}
	for _, raw := range input {
		tag := strings.TrimPrefix(strings.TrimSpace(raw), "#")
		if utf8.RuneCountInString(tag) > 100 || !wholeTagPattern.MatchString(tag) {
			return nil, false
		}
		if !slices.Contains(tags, tag) {
			tags = append(tags, tag)
		}
	}
	return tags, true
}

func applyOrganizeTags(note *storedNote, add, remove []string) error {
	if len(add)+len(remove) == 0 {
		return nil
	}
	var body strings.Builder
	last, leadingStart := 0, 0
	beforeSpans := noteTagSpans(note.Content)
	for _, span := range beforeSpans {
		if slices.Contains(remove, span.tag) {
			if newline := strings.LastIndexByte(note.Content[last:span.start], '\n'); newline >= 0 {
				leadingStart = last + newline + 1
			}
			body.WriteString(note.Content[last:span.start])
			last = span.end
			if strings.TrimLeft(note.Content[leadingStart:span.start], " \t") == "" {
				for last < len(note.Content) && (note.Content[last] == ' ' || note.Content[last] == '\t') {
					last++
				}
				leadingStart = last
			}
		}
	}
	body.WriteString(note.Content[last:])
	content := body.String()
	tags := nativeTags(content)
	appendTags := []string{}
	for _, tag := range add {
		if !slices.Contains(tags, tag) {
			appendTags = append(appendTags, "#"+tag)
		}
	}
	if len(appendTags) > 0 {
		trimmed := strings.TrimRightFunc(content, unicode.IsSpace)
		lineStart := strings.LastIndexByte(trimmed, '\n') + 1
		line := trimmed[lineStart:]
		fields := strings.Fields(line)
		spans := noteTagSpans(content)
		trailingLine := len(fields) > 0 && len(spans) >= len(fields)
		if trailingLine {
			for index, span := range spans[len(spans)-len(fields):] {
				if span.start < lineStart || "#"+span.tag != fields[index] {
					trailingLine = false
					break
				}
			}
		}
		if trailingLine {
			content = trimmed + " " + strings.Join(appendTags, " ") + content[len(trimmed):]
		} else {
			if content != "" && !strings.HasSuffix(content, "\n\n") {
				if !strings.HasSuffix(content, "\n") {
					content += "\n"
				}
				content += "\n"
			}
			content += strings.Join(appendTags, " ")
		}
		tags = nativeTags(content)
		for _, tag := range add {
			if !slices.Contains(tags, tag) {
				return failure("INVALID_ARGUMENT", "Tags cannot be appended outside the note's Markdown block", 422, false)
			}
		}
	}
	note.Content, note.Tags = content, mergePreservedTags(note.Tags, tagsFromSpans(beforeSpans), tags, add, remove)
	return nil
}

func mergePreservedTags(existingTags, oldInlineTags, newInlineTags, explicitAdd, explicitRemove []string) []string {
	merged := make([]string, 0, len(existingTags)+len(newInlineTags)+len(explicitAdd))
	for _, tag := range existingTags {
		retained := slices.Contains(newInlineTags, tag) || slices.Contains(explicitAdd, tag) ||
			(!slices.Contains(oldInlineTags, tag) && !slices.Contains(explicitRemove, tag))
		if retained && !slices.Contains(merged, tag) {
			merged = append(merged, tag)
		}
	}
	for _, tags := range [][]string{newInlineTags, explicitAdd} {
		for _, tag := range tags {
			if !slices.Contains(merged, tag) {
				merged = append(merged, tag)
			}
		}
	}
	return merged
}
