package moerise

import (
	"cmp"
	"math"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"
	"unicode"
)

var (
	boughURLs = regexp.MustCompile(`(?i)\b(?:https?://|www\.)\S+`)
	boughLogs = regexp.MustCompile(`(?i)^(?:\d{4}[-/]\d\d[-/]\d\d[T ]\d\d:\d\d|(?:\[[^\]]+\]\s*)?(?:TRACE|DEBUG|INFO|WARN(?:ING)?|ERROR|FATAL)[\s:\[])`)
)

func boughOriginal(content string) string {
	if !strings.Contains(content, "\n") {
		line := strings.TrimSpace(content)
		if !strings.HasPrefix(line, "#") && !strings.HasPrefix(line, "```") && !strings.HasPrefix(line, "~~~") &&
			!boughLogs.MatchString(line) {
			lower := strings.ToLower(line)
			if strings.Contains(lower, "://") || strings.Contains(lower, "www.") {
				return strings.TrimSpace(boughURLs.ReplaceAllString(line, ""))
			}
			return line
		}
	}
	var output strings.Builder
	var fence string
	for line := range strings.SplitSeq(content, "\n") {
		line = strings.TrimSpace(line)
		if fence != "" {
			if strings.HasPrefix(line, fence) {
				fence = ""
			}
			continue
		}
		if strings.HasPrefix(line, "```") || strings.HasPrefix(line, "~~~") {
			fence = line[:3]
			continue
		}
		if line == "" || boughLogs.MatchString(line) {
			continue
		}
		onlyTags := strings.HasPrefix(line, "#")
		if onlyTags {
			for word := range strings.FieldsSeq(line) {
				if len(word) < 2 || word[0] != '#' {
					onlyTags = false
					break
				}
			}
		}
		if !onlyTags {
			output.WriteString(boughURLs.ReplaceAllString(line, ""))
			output.WriteByte('\n')
		}
	}
	return strings.TrimSpace(output.String())
}

func boughDocumentScore(note boughDocument, motif int) float64 {
	var score float64
	switch elapsed := note.updated.Sub(note.created); {
	case elapsed >= 30*24*time.Hour:
		score = 35
	case elapsed >= 7*24*time.Hour:
		score = 28
	case elapsed >= 24*time.Hour:
		score = 18
	}
	if note.wordCount >= 20 {
		score += 35 * min(1, math.Log(float64(note.wordCount)/20)/math.Log(25))
	}
	anchors := 0
	if note.image {
		anchors += 12
	}
	if len(note.tags) >= 2 {
		anchors += 8
	}
	if len(note.relations) > 0 {
		anchors += 8
	}
	return score + float64(min(20, anchors)+min(15, 3*motif))
}

func boughBlossoms(notes []boughDocument, groups []boughGroup, motifs []int, now time.Time) []string {
	budget, recentBudget := 16, 5
	switch {
	case len(notes) <= 15:
		budget, recentBudget = 3, 2
	case len(notes) <= 50:
		budget, recentBudget = 6, 3
	case len(notes) <= 180:
		budget, recentBudget = 9, 4
	case len(notes) <= 700:
		budget = 13
	}
	flowers := make([]string, len(notes))
	remaining := budget
	pinnedLeft := budget * 6 / 10
	for index := len(notes) - 1; index >= 0; index-- {
		if notes[index].pinned {
			flowers[index] = "red_bud"
			if pinnedLeft > 0 {
				flowers[index] = "pinned"
				pinnedLeft--
				remaining--
			}
		}
	}
	today := time.Date(now.Year(), now.Month(), now.Day(), 0, 0, 0, 0, now.Location())
	recentStart, recentEnd := today.AddDate(0, 0, -13), today.AddDate(0, 0, 1)
	recent := make([][]int, len(groups))
	for group, branch := range groups {
		for _, index := range branch.notes {
			note := notes[index]
			if !note.pinned && !note.created.Before(recentStart) && note.created.Before(recentEnd) {
				flowers[index] = "red_bud"
				recent[group] = append(recent[group], index)
			}
		}
		slices.Sort(recent[group])
	}
	for selected := 0; selected < recentBudget && remaining > 0; {
		previous := selected
		for group, items := range recent {
			if len(items) > 0 {
				flowers[items[len(items)-1]] = "recent"
				recent[group] = items[:len(items)-1]
				remaining--
				selected++
				if selected == recentBudget || remaining == 0 {
					break
				}
			}
		}
		if previous == selected {
			break
		}
	}
	type scored struct {
		index int
		score float64
	}
	byYear := map[int][][]scored{}
	years := []int{}
	for group, branch := range groups {
		for _, index := range branch.notes {
			if flowers[index] != "" {
				continue
			}
			year := notes[index].created.Year()
			if byYear[year] == nil {
				years = append(years, year)
				byYear[year] = make([][]scored, len(groups))
			}
			byYear[year][group] = append(byYear[year][group], scored{index, boughDocumentScore(notes[index], motifs[index])})
		}
	}
	slices.Sort(years)
	bestFirst := func(first, second scored) int {
		if order := cmp.Compare(second.score, first.score); order != 0 {
			return order
		}
		return cmp.Compare(first.index, second.index)
	}
	for _, year := range years {
		for _, items := range byYear[year] {
			slices.SortFunc(items, bestFirst)
		}
	}
	used := make(map[int][]int, len(years))
	for _, year := range years {
		used[year] = make([]int, len(groups))
	}
	for remaining > 0 {
		previous := remaining
		for _, year := range years {
			group := -1
			best := scored{}
			for index, items := range byYear[year] {
				if len(items) == 0 {
					continue
				}
				if group < 0 || used[year][index] < used[year][group] ||
					used[year][index] == used[year][group] && bestFirst(items[0], best) < 0 {
					group, best = index, items[0]
				}
			}
			if group >= 0 {
				flowers[best.index] = "milestone"
				used[year][group]++
				byYear[year][group] = byYear[year][group][1:]
				remaining--
				if remaining == 0 {
					break
				}
			}
		}
		if remaining == previous {
			break
		}
	}
	return flowers
}

type boughEcho struct {
	from, to int
	weight   float64
	distant  bool
}

type boughPair struct {
	from, to   int
	similarity float32
}

func boughSimilarities(notes []boughDocument, pairs []boughPair) {
	workers := max(1, min(4, processCPUs(), len(pairs)/4096))
	score := func(batch []boughPair) {
		for index := range batch {
			pair := &batch[index]
			pair.similarity = boughDot(notes[pair.from].vector, notes[pair.to].vector)
		}
	}
	if workers == 1 {
		score(pairs)
		return
	}
	var group sync.WaitGroup
	for worker := 1; worker < workers; worker++ {
		batch := pairs[len(pairs)*worker/workers : len(pairs)*(worker+1)/workers]
		group.Go(func() { score(batch) })
	}
	score(pairs[:len(pairs)/workers])
	group.Wait()
}

func boughEchoes(notes []boughDocument, groups []boughGroup) ([]int, []MapLink) {
	motifs := make([]int, len(notes))
	links := []MapLink{}
	if len(groups) < 2 {
		return motifs, links
	}
	branches := make([]int, len(notes))
	for group, branch := range groups {
		for _, index := range branch.notes {
			branches[index] = group
		}
	}
	byName := make(map[string]int, len(notes))
	words, tags := map[string][]int{}, map[string][]int{}
	for index, note := range notes {
		byName[note.name] = index
		for _, word := range note.keywords {
			words[word] = append(words[word], index)
		}
		for _, tag := range note.tags {
			if tag != groups[branches[index]].tag {
				tags[tag] = append(tags[tag], index)
			}
		}
	}
	for word, items := range words {
		if len(items)*5 > len(notes) {
			delete(words, word)
		} else {
			words[word] = boughDisperse(items)
		}
	}
	for tag, items := range tags {
		tags[tag] = boughDisperse(items)
	}
	type candidatesForNote struct {
		items    [32]int
		count    int
		explicit int
	}
	candidates := make([]candidatesForNote, len(notes))
	seen := make([]int, len(notes))
	keywords := make([][]string, len(notes))
	timestamps := make([]int64, len(notes))
	for index, note := range notes {
		timestamps[index] = note.created.Unix()
		for _, word := range note.keywords {
			if words[word] != nil {
				keywords[index] = append(keywords[index], word)
			}
		}
	}
	for index := range notes {
		note, entry := &notes[index], &candidates[index]
		collect := func(candidate int) {
			if entry.count < len(entry.items) && branches[index] != branches[candidate] && seen[candidate] != index+1 {
				seen[candidate] = index + 1
				entry.items[entry.count] = candidate
				entry.count++
			}
		}
		for _, name := range note.relations {
			if candidate, found := byName[name]; found {
				collect(candidate)
			}
		}
		entry.explicit = entry.count
		bucket := func(items []int) {
			for _, candidate := range items {
				collect(candidate)
				if entry.count == len(entry.items) {
					break
				}
			}
		}
		for _, tag := range note.tags {
			if entry.count == len(entry.items) {
				break
			}
			bucket(tags[tag])
		}
		for _, word := range keywords[index] {
			if entry.count == len(entry.items) {
				break
			}
			bucket(words[word])
		}
	}
	const dotBudget = 40000
	var pairs []boughPair
	echoes := make([]boughEcho, 0, len(notes))
	for index := range notes {
		note, entry := &notes[index], &candidates[index]
		for rank, candidate := range entry.items[:entry.count] {
			reverse := &candidates[candidate]
			if candidate < index && slices.Contains(reverse.items[:reverse.count], index) {
				continue
			}
			other := &notes[candidate]
			if len(note.vector) > 0 && len(note.vector) == len(other.vector) {
				if len(pairs) < dotBudget {
					if pairs == nil {
						pairs = make([]boughPair, 0, min(dotBudget, len(notes)*16))
					}
					pairs = append(pairs, boughPair{from: index, to: candidate})
				}
				continue
			}
			weight := 0.0
			if rank < entry.explicit || slices.Contains(reverse.items[:reverse.explicit], index) {
				weight = .85
			} else if similarity := boughJaccard(keywords[index], keywords[candidate]); similarity >= .28 {
				weight = .60 + .30*(similarity-.28)/.72
			}
			if weight > 0 {
				days := max(timestamps[index]-timestamps[candidate], timestamps[candidate]-timestamps[index]) / 86400
				echoes = append(echoes, boughEcho{min(index, candidate), max(index, candidate), weight, days >= 90})
			}
		}
	}
	boughSimilarities(notes, pairs)
	for _, pair := range pairs {
		if !(pair.similarity >= .72) {
			continue
		}
		days := max(timestamps[pair.from]-timestamps[pair.to], timestamps[pair.to]-timestamps[pair.from]) / 86400
		if days >= 30 {
			motifs[pair.from]++
			motifs[pair.to]++
		}
		echoes = append(echoes, boughEcho{min(pair.from, pair.to), max(pair.from, pair.to), min(1, float64(pair.similarity)), days >= 90})
	}
	slices.SortFunc(echoes, func(first, second boughEcho) int {
		if first.distant != second.distant {
			if first.distant {
				return -1
			}
			return 1
		}
		if order := cmp.Compare(second.weight, first.weight); order != 0 {
			return order
		}
		if order := cmp.Compare(first.from, second.from); order != 0 {
			return order
		}
		return cmp.Compare(first.to, second.to)
	})
	degrees := make([]int, len(notes))
	for _, edge := range echoes {
		if degrees[edge.from] < 2 && degrees[edge.to] < 2 {
			degrees[edge.from]++
			degrees[edge.to]++
			links = append(links, MapLink{notes[edge.from].name, notes[edge.to].name, edge.weight})
		}
	}
	return motifs, links
}

func boughDisperse(items []int) []int {
	const bucketLimit = 24
	if len(items) <= bucketLimit {
		return items
	}
	sample := make([]int, bucketLimit)
	for index := range sample {
		sample[index] = items[index*(len(items)-1)/(bucketLimit-1)]
	}
	return sample
}

func boughDot(first, second []float32) float32 {
	var sumA, sumB, sumC, sumD float32
	index := 0
	length := min(len(first), len(second))
	for ; index+3 < length; index += 4 {
		left, right := first[index:index+4], second[index:index+4]
		sumA += left[0] * right[0]
		sumB += left[1] * right[1]
		sumC += left[2] * right[2]
		sumD += left[3] * right[3]
	}
	sum := sumA + sumB + sumC + sumD
	for ; index < length; index++ {
		sum += first[index] * second[index]
	}
	return sum
}

func boughJaccard(first, second []string) float64 {
	left, right, shared := 0, 0, 0
	for left < len(first) && right < len(second) {
		switch {
		case first[left] < second[right]:
			left++
		case second[right] < first[left]:
			right++
		default:
			left++
			right++
			shared++
		}
	}
	if shared < 2 {
		return 0
	}
	return float64(shared) / float64(len(first)+len(second)-shared)
}

func boughWordCount(original string) int {
	count := 0
	for _, character := range original {
		if !unicode.IsSpace(character) {
			count++
		}
	}
	return count
}

func boughPrefix(content string, limit int) string {
	if len(content) <= limit {
		return content
	}
	for index := range content {
		if limit == 0 {
			return content[:index]
		}
		limit--
	}
	return content
}
