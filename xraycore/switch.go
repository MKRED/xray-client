package xraycore

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"

	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/outbound"
	"github.com/xtls/xray-core/features/routing"
	"github.com/xtls/xray-core/infra/conf"
)

// Переключение серверов без перезапуска ядра, как в Windows-клиенте.
// Все серверы — исходящие в одном ядре, правила ведут на балансировщик,
// а сервер выбирается как его цель. Решение принимается при открытии
// соединения, поэтому уже открытые соединения остаются на прежнем сервере.

var errStopped = errors.New("ядро остановлено")

func (c *Core) running() (*core.Instance, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.inst == nil {
		return nil, errStopped
	}
	return c.inst, nil
}

// Use направляет новые соединения балансировщика balancer на исходящий target.
func (c *Core) Use(balancer, target string) error {
	inst, err := c.running()
	if err != nil {
		return err
	}
	if !hasHandler(inst, target) {
		return fmt.Errorf("нет исходящего %s", target)
	}
	o, ok := inst.GetFeature(routing.RouterType()).(routing.BalancerOverrider)
	if !ok {
		return errors.New("маршрутизатор не поддерживает выбор цели")
	}
	return o.SetOverrideTarget(balancer, target)
}

// Current — текущая цель балансировщика или "", если она не задана.
func (c *Core) Current(balancer string) string {
	inst, err := c.running()
	if err != nil {
		return ""
	}
	o, ok := inst.GetFeature(routing.RouterType()).(routing.BalancerOverrider)
	if !ok {
		return ""
	}
	t, _ := o.GetOverrideTarget(balancer)
	return t
}

// HasOutbound — есть ли в ядре исходящий с таким тегом.
func (c *Core) HasOutbound(tag string) bool {
	inst, err := c.running()
	return err == nil && hasHandler(inst, tag)
}

// AddOutbound добавляет исходящий из JSON (как элемент "outbounds" конфига).
// Исходящий с тем же тегом заменяется.
func (c *Core) AddOutbound(config string) error {
	inst, err := c.running()
	if err != nil {
		return err
	}
	oc := new(conf.OutboundDetourConfig)
	if err := json.Unmarshal([]byte(config), oc); err != nil {
		return fmt.Errorf("исходящий: %w", err)
	}
	built, err := oc.Build()
	if err != nil {
		return fmt.Errorf("исходящий %s: %w", oc.Tag, err)
	}
	if hasHandler(inst, oc.Tag) {
		_ = manager(inst).RemoveHandler(context.Background(), oc.Tag)
	}
	return core.AddOutboundHandler(inst, built)
}

// RemoveOutbound убирает исходящий. Открытые через него соединения не закрываются.
func (c *Core) RemoveOutbound(tag string) error {
	inst, err := c.running()
	if err != nil {
		return err
	}
	if !hasHandler(inst, tag) {
		return nil
	}
	return manager(inst).RemoveHandler(context.Background(), tag)
}

func router(inst *core.Instance) routing.Router {
	r, _ := inst.GetFeature(routing.RouterType()).(routing.Router)
	return r
}

func manager(inst *core.Instance) outbound.Manager {
	return inst.GetFeature(outbound.ManagerType()).(outbound.Manager)
}

func hasHandler(inst *core.Instance, tag string) bool {
	return tag != "" && manager(inst).GetHandler(tag) != nil
}
