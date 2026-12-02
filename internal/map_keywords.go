package moerise

import (
	"regexp"
	"slices"
	"strings"
	"unicode"
	"unicode/utf8"
)

var (
	excerptFencePattern  = regexp.MustCompile("(?m)^\\s*(?:```|~~~).*$")
	excerptRulePattern   = regexp.MustCompile(`(?m)^\s*(?:[-*_]\s*){3,}$`)
	excerptPrefixPattern = regexp.MustCompile(`(?m)^(?:\s*(?:#{1,6}\s+|>+\s*|(?:[-*+]|\d+[.)])\s+(?:\[[ xX]\]\s+)?))+`)
	excerptImagePattern  = regexp.MustCompile(`!\[([^\]]*)\]\([^)]*\)`)
	excerptLinkPattern   = regexp.MustCompile(`\[([^\]]+)\]\([^)]*\)`)
	excerptInlinePattern = regexp.MustCompile("`([^`]*)`|\\*\\*([^*]*)\\*\\*|__([^_]*)__|~~([^~]*)~~")
	excerptMarks         = strings.NewReplacer("*", "", "`", "", "~", "")
)

func trimRunes(value string, limit int) string {
	var clean strings.Builder
	clean.Grow(min(len(value), limit*3))
	written, pendingSpace := 0, false
	for _, character := range value {
		if unicode.IsSpace(character) {
			pendingSpace = written > 0
			continue
		}
		if written == limit || pendingSpace && written+1 == limit {
			clean.WriteRune('…')
			break
		}
		if pendingSpace {
			clean.WriteByte(' ')
			written++
			pendingSpace = false
		}
		clean.WriteRune(character)
		written++
	}
	return clean.String()
}

func mapPointExcerpt(content string, attachments []map[string]any) string {
	text := content
	if strings.ContainsAny(text, "`~") {
		text = excerptFencePattern.ReplaceAllString(text, " ")
	}
	if strings.ContainsAny(text, "-*_") {
		text = excerptRulePattern.ReplaceAllString(text, " ")
	}
	first := strings.TrimLeft(text, " \t\r")
	if strings.Contains(text, "\n") || (len(first) > 0 && strings.ContainsRune("#>-*+0123456789", rune(first[0]))) {
		text = excerptPrefixPattern.ReplaceAllString(text, "")
	}
	if strings.Contains(text, "[") {
		text = excerptImagePattern.ReplaceAllString(text, "$1")
		text = excerptLinkPattern.ReplaceAllString(text, "$1")
	}
	if strings.ContainsAny(text, "`*~_") {
		text = excerptInlinePattern.ReplaceAllString(text, "$1$2$3$4")
		text = excerptMarks.Replace(text)
	}
	if cleaned := trimRunes(text, 90); cleaned != "" {
		return cleaned
	}
	for _, item := range attachments {
		name, _ := item["filename"].(string)
		if cleaned := trimRunes(name, 90); cleaned != "" {
			return cleaned
		}
	}
	return ""
}

func mapKeywords(content string) []string {
	stop := "的了是在和与也就都而或把被让这那一个我们你它有不着地得为及到很更"
	englishStop := " the and for with that this from have will your you are was were has its into then than not but "
	terms := map[string]bool{}
	for word := range strings.FieldsFuncSeq(strings.ToLower(content), func(r rune) bool {
		return !unicode.IsLetter(r) || unicode.Is(unicode.Han, r) && strings.ContainsRune(stop, r)
	}) {
		first, _ := utf8.DecodeRuneInString(word)
		if !unicode.Is(unicode.Han, first) {
			if count := utf8.RuneCountInString(word); count >= 3 && count <= 24 && !strings.Contains(englishStop, " "+word+" ") {
				terms[word] = true
			}
		} else if runes := []rune(word); len(runes) <= 6 {
			if len(runes) >= 2 {
				terms[word] = true
			}
		} else {
			for length := 2; length <= 4; length++ {
				for i := 0; i+length <= len(runes); i++ {
					terms[string(runes[i:i+length])] = true
				}
			}
		}
		if len(terms) >= 128 {
			break
		}
	}
	result := make([]string, 0, len(terms))
	for term := range terms {
		result = append(result, term)
	}
	slices.Sort(result)
	return result
}
