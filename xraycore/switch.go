package xraycore

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"

	"github.com/mkred/xray-client/xraycore/internal/profile"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/outbound"
	"github.com/xtls/xray-core/features/routing"
	"github.com/xtls/xray-core/infra/conf"
)

// Переключение серверов без перезапуска ядра, как в Windows-клиенте.
// Все серверы — исходящие в одном ядре, правила ведут на балансировщик,
// обработчик которого управляет только соединениями своего маршрута.

var errStopped = errors.New("ядро остановлено")

func (c *Core) running() (*core.Instance, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.inst == nil {
		return nil, errStopped
	}
	return c.inst, nil
}

// Use сначала меняет выход, затем завершает соединения старой цели.
func (c *Core) Use(balancer, target string) error {
	_, err := c.SwitchTarget(balancer, target)
	return err
}

// SwitchTarget возвращает отдельный счётчик, при повторном выборе — nil.
func (c *Core) SwitchTarget(balancer, target string) (*Closure, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.inst == nil {
		return nil, errStopped
	}
	r := c.balancers[balancer]
	if r == nil {
		return nil, fmt.Errorf("нет балансировщика %s", balancer)
	}
	h := manager(c.inst).GetHandler(target)
	if _, internal := h.(*routeOutbound); h == nil || internal {
		return nil, fmt.Errorf("нет исходящего %s", target)
	}
	return r.switchTo(h), nil
}

// Current — текущая цель балансировщика или "", если она не задана.
func (c *Core) Current(balancer string) string {
	c.mu.Lock()
	defer c.mu.Unlock()
	if r := c.balancers[balancer]; r != nil {
		return r.current()
	}
	return ""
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
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.inst != inst {
		return errStopped
	}
	m := manager(inst)
	old := m.GetHandler(oc.Tag)
	if _, internal := old.(*routeOutbound); internal {
		return errors.New("служебный исходящий маршрута")
	}
	next, err := profile.Build(inst, oc)
	if err != nil {
		return fmt.Errorf("исходящий %s: %w", oc.Tag, err)
	}
	if old != nil {
		if err := m.RemoveHandler(context.Background(), oc.Tag); err != nil {
			next.Close()
			return err
		}
	}
	if err := m.AddHandler(context.Background(), next); err != nil {
		next.Close()
		if old != nil {
			_ = m.AddHandler(context.Background(), old)
		}
		return err
	}
	if old != nil {
		c.replaceTarget(oc.Tag, next)
		old.Close()
	}
	return nil
}

// RemoveOutbound отключает маршруты, у которых удалён действующий выход.
func (c *Core) RemoveOutbound(tag string) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.inst == nil {
		return errStopped
	}
	m := manager(c.inst)
	old := m.GetHandler(tag)
	if _, internal := old.(*routeOutbound); internal {
		return errors.New("служебный исходящий маршрута")
	}
	if old == nil {
		return nil
	}
	if err := m.RemoveHandler(context.Background(), tag); err != nil {
		return err
	}
	c.replaceTarget(tag, nil)
	return old.Close()
}

func (c *Core) replaceTarget(tag string, next outbound.Handler) {
	for _, r := range c.balancers {
		if r.current() == tag {
			r.switchTo(next)
		}
	}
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
