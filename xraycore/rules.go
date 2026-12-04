package xraycore

import (
	"encoding/json"
	"errors"
	"fmt"
	"strconv"

	"github.com/xtls/xray-core/common/geodata"
	"github.com/xtls/xray-core/common/serial"
	"github.com/xtls/xray-core/infra/conf"
)

// Смена правил маршрутизации без перезапуска ядра, как в Windows-клиенте.
// Решение о маршруте принимается при открытии соединения, поэтому уже открытые
// соединения новые правила не затрагивают: они живут, пока не закроются сами.

// tagRules проставляет каждому правилу раздела routing свой ruleTag (g<gen>-<номер>),
// чтобы потом снять его по тегу, и возвращает теги правил и балансировщиков.
func tagRules(config string, gen int) (string, []string, []string, error) {
	var root map[string]json.RawMessage
	if err := json.Unmarshal([]byte(config), &root); err != nil {
		return "", nil, nil, fmt.Errorf("конфиг: %w", err)
	}
	raw, ok := root["routing"]
	if !ok {
		return config, nil, nil, nil
	}
	routing, tags, bals, err := tagRouting(raw, gen)
	if err != nil {
		return "", nil, nil, err
	}
	root["routing"] = routing
	out, err := json.Marshal(root)
	if err != nil {
		return "", nil, nil, err
	}
	return string(out), tags, bals, nil
}

func tagRouting(raw json.RawMessage, gen int) (json.RawMessage, []string, []string, error) {
	var routing map[string]json.RawMessage
	if err := json.Unmarshal(raw, &routing); err != nil {
		return nil, nil, nil, fmt.Errorf("routing: %w", err)
	}
	var rules []map[string]any
	if r, ok := routing["rules"]; ok {
		if err := json.Unmarshal(r, &rules); err != nil {
			return nil, nil, nil, fmt.Errorf("rules: %w", err)
		}
	}
	tags := make([]string, len(rules))
	for i, r := range rules {
		tags[i] = "g" + strconv.Itoa(gen) + "-" + strconv.Itoa(i)
		r["ruleTag"] = tags[i]
	}
	var bals []struct {
		Tag string `json:"tag"`
	}
	if b, ok := routing["balancers"]; ok {
		if err := json.Unmarshal(b, &bals); err != nil {
			return nil, nil, nil, fmt.Errorf("balancers: %w", err)
		}
	}
	balTags := make([]string, 0, len(bals))
	for _, b := range bals {
		balTags = append(balTags, b.Tag)
	}
	r, err := json.Marshal(rules)
	if err != nil {
		return nil, nil, nil, err
	}
	routing["rules"] = r
	out, err := json.Marshal(routing)
	return out, tags, balTags, err
}

// SetRouting заменяет все правила маршрутизации работающего ядра на ходу.
// routing — JSON в формате раздела "routing" конфига ({"rules": […], "balancers": […]}).
// Новые балансировщики добавляются; уже существующие остаются как есть, вместе с их
// целью (второй раз балансировщик с тем же тегом добавить нельзя). Остальные поля
// раздела (domainStrategy и т. п.) на ходу не меняются.
//
// Новые правила добавляются в конец раньше, чем снимаются старые, поэтому ни одно новое
// соединение не проскочит мимо правил.
func (c *Core) SetRouting(routing string) error {
	inst, err := c.running()
	if err != nil {
		return err
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.inst != inst {
		return errStopped
	}
	gen := c.gen + 1
	tagged, tags, bals, err := tagRouting(json.RawMessage(routing), gen)
	if err != nil {
		return err
	}
	var routingMap map[string]json.RawMessage
	_ = json.Unmarshal(tagged, &routingMap)

	// Только новые балансировщики
	var all []map[string]any
	if b, ok := routingMap["balancers"]; ok {
		if err := json.Unmarshal(b, &all); err != nil {
			return fmt.Errorf("balancers: %w", err)
		}
	}
	fresh := make([]map[string]any, 0, len(all))
	var freshTags []string
	for i, b := range all {
		if !c.balancers[bals[i]] {
			fresh = append(fresh, b)
			freshTags = append(freshTags, bals[i])
		}
	}
	cfg := map[string]any{"rules": json.RawMessage(routingMap["rules"])}
	if routingMap["rules"] == nil {
		cfg["rules"] = []any{}
	}
	if len(fresh) > 0 {
		cfg["balancers"] = fresh
	}
	raw, _ := json.Marshal(cfg)
	rc := new(conf.RouterConfig)
	if err := json.Unmarshal(raw, rc); err != nil {
		return fmt.Errorf("правила: %w", err)
	}
	built, err := rc.Build()
	if err != nil {
		return fmt.Errorf("правила: %w", err)
	}
	r := router(inst)
	if r == nil {
		return errors.New("нет маршрутизатора")
	}
	if err := r.AddRule(serial.ToTypedMessage(built), true); err != nil {
		return fmt.Errorf("правила: %w", err)
	}
	for _, t := range c.ruleTags {
		_ = r.RemoveRule(t)
	}
	for _, t := range freshTags {
		c.balancers[t] = true
	}
	c.gen, c.ruleTags = gen, tags
	return nil
}

// RuleTags — теги действующих правил по порядку (для тестов и лога).
func (c *Core) RuleTags() string {
	inst, err := c.running()
	if err != nil {
		return ""
	}
	r := router(inst)
	if r == nil {
		return ""
	}
	s := ""
	for i, rt := range r.ListRule() {
		if i > 0 {
			s += ","
		}
		s += rt.GetRuleTag()
	}
	return s
}

// ReloadGeo перечитывает базы geoip/geosite во всех действующих правилах
// (после того как приложение скачало свежие файлы).
func ReloadGeo() error {
	return errors.Join(geodata.IPReg.Reload(), geodata.DomainReg.Reload())
}
