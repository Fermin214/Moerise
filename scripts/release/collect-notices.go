package main

import (
	"bytes"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"maps"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
)

type goModule struct {
	Path, Version, Dir string
	Main               bool
}

type webPackage struct {
	Name, Version, License string
}

type noticeFile struct {
	source, destination string
}

func main() {
	if len(os.Args) != 3 {
		fmt.Fprintln(os.Stderr, "usage: collect-notices <editor-notices.json> <output directory>")
		os.Exit(2)
	}
	if err := collectNotices(os.Args[1], os.Args[2]); err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func collectNotices(webInventory, output string) error {
	modules, vendored, err := linkedModules()
	if err != nil {
		return err
	}
	data, err := os.ReadFile(webInventory)
	if err != nil {
		return err
	}
	var packages []webPackage
	if err := json.Unmarshal(data, &packages); err != nil {
		return err
	}
	if len(packages) == 0 {
		return errors.New("the bundled editor dependency inventory is empty")
	}
	licenseDir := filepath.Join(output, "third-party-licenses")
	for _, file := range []noticeFile{
		{"LICENSE", filepath.Join(output, "LICENSE")},
		{"LICENSE", filepath.Join(licenseDir, "Moerise", "LICENSE")},
		{"web/MEMOS-LICENSE", filepath.Join(output, "MEMOS-LICENSE")},
		{"web/MEMOS-LICENSE", filepath.Join(licenseDir, "Memos", "MEMOS-LICENSE")},
	} {
		if err := copyNotice(file.source, file.destination); err != nil {
			return err
		}
	}
	if err := copyModuleNotices("Go", runtime.GOROOT(), filepath.Join(licenseDir, "Go")); err != nil {
		return err
	}

	var list strings.Builder
	fmt.Fprintf(&list, "# Moerise 第三方许可\n\n- Go 标准库 `%s`\n- 内嵌 Web 的 Memos 复用资产 `web/MEMOS-LICENSE`\n\n## CodeMirror 前端打包依赖\n\n", runtime.Version())
	slices.SortFunc(packages, func(left, right webPackage) int { return strings.Compare(left.Name, right.Name) })
	for _, pkg := range packages {
		if pkg.Name == "" || pkg.Version == "" || strings.TrimSpace(pkg.License) == "" {
			return fmt.Errorf("missing editor license metadata: %q", pkg.Name)
		}
		fmt.Fprintf(&list, "- `%s` `%s`\n", pkg.Name, pkg.Version)
		if err := writeNotice(filepath.Join(licenseDir, "npm", pkg.Name, "LICENSE"), []byte(pkg.License)); err != nil {
			return err
		}
	}
	for _, group := range []struct {
		name, directory string
		modules         map[string]goModule
	}{
		{"Go 模块", "modules", modules},
		{"Go 标准库随附模块", "vendor", vendored},
	} {
		fmt.Fprintf(&list, "\n## %s\n\n", group.name)
		for _, name := range slices.Sorted(maps.Keys(group.modules)) {
			module := group.modules[name]
			fmt.Fprintf(&list, "- `%s` `%s`\n", name, module.Version)
			if err := copyModuleNotices(name, module.Dir, filepath.Join(licenseDir, "Go", group.directory, name)); err != nil {
				return err
			}
		}
	}
	return writeNotice(filepath.Join(output, "THIRD-PARTY-NOTICES.md"), []byte(list.String()))
}

func linkedModules() (map[string]goModule, map[string]goModule, error) {
	vendorRoot := filepath.Join(runtime.GOROOT(), "src", "vendor")
	inventory, err := os.ReadFile(filepath.Join(vendorRoot, "modules.txt"))
	if err != nil {
		return nil, nil, err
	}
	vendorPackages := map[string]goModule{}
	var module goModule
	for line := range strings.SplitSeq(string(inventory), "\n") {
		if strings.HasPrefix(line, "# ") {
			fields := strings.Fields(line)
			if len(fields) != 3 {
				return nil, nil, fmt.Errorf("invalid Go standard-library module: %s", line)
			}
			module = goModule{Path: fields[1], Version: fields[2], Dir: filepath.Join(vendorRoot, fields[1])}
		} else if line != "" && !strings.HasPrefix(line, "#") {
			vendorPackages[line] = module
		}
	}

	cmd := exec.Command("go", "list", "-mod=readonly", "-deps", "-json", ".")
	cmd.Env = append(os.Environ(), "GOPROXY=off")
	cmd.Stderr = os.Stderr
	data, err := cmd.Output()
	if err != nil {
		return nil, nil, err
	}
	modules, vendored := map[string]goModule{}, map[string]goModule{}
	decoder := json.NewDecoder(bytes.NewReader(data))
	for {
		var pkg struct {
			ImportPath string
			Standard   bool
			Module     *goModule
		}
		if err := decoder.Decode(&pkg); errors.Is(err, io.EOF) {
			return modules, vendored, nil
		} else if err != nil {
			return nil, nil, err
		}
		if pkg.Module != nil && !pkg.Module.Main {
			modules[pkg.Module.Path] = *pkg.Module
		}
		if name, ok := strings.CutPrefix(pkg.ImportPath, "vendor/"); pkg.Standard && ok {
			module, exists := vendorPackages[name]
			if !exists {
				return nil, nil, fmt.Errorf("missing Go standard-library module for %s", name)
			}
			vendored[module.Path] = module
		}
	}
}

func copyModuleNotices(name, source, destination string) error {
	entries, err := os.ReadDir(source)
	if err != nil {
		return fmt.Errorf("%s: %w", name, err)
	}
	found := false
	for _, entry := range entries {
		filename := entry.Name()
		upper := strings.ToUpper(filename)
		if !entry.Type().IsRegular() || !slices.ContainsFunc([]string{"LICENSE", "NOTICE", "COPYING", "PATENTS"}, func(prefix string) bool {
			return strings.HasPrefix(upper, prefix)
		}) {
			continue
		}
		if err := copyNotice(filepath.Join(source, filename), filepath.Join(destination, filename)); err != nil {
			return err
		}
		found = true
	}
	if !found {
		return fmt.Errorf("no license or notice files for %s", name)
	}
	return nil
}

func copyNotice(source, destination string) error {
	data, err := os.ReadFile(source)
	if err != nil {
		return err
	}
	return writeNotice(destination, data)
}

func writeNotice(destination string, data []byte) error {
	if err := os.MkdirAll(filepath.Dir(destination), 0755); err != nil {
		return err
	}
	return os.WriteFile(destination, data, 0644)
}
