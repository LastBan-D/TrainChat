//! B02: мост дерева доступности Slint в Android Accessibility Framework.
//!
//! Slint 1.19.1 на Android рисует интерфейс через NativeActivity и не отдаёт
//! дерево доступности. Здесь дерево `ItemRc` (роли/подписи `accessible-*`,
//! состояние, геометрия) периодически превращается в JSON-снимок, а
//! Java-провайдер `AccessibilityBridge` отдаёт его как виртуальные узлы
//! `AccessibilityNodeProvider` (видны UI Automator и TalkBack).
//!
//! Потоки: объекты Slint (`ItemRc`, `Window`) живут на потоке событий Slint.
//! Java-провайдер читает последний готовый снимок (`nativeSnapshot`) и
//! отправляет действия (`nativeAction`), которые выполняются в очереди
//! событий Slint.

use std::cell::{Cell, RefCell};
use std::collections::{HashMap, HashSet};
use std::ptr::NonNull;
use std::rc::Rc;
use std::sync::{Mutex, OnceLock};
use std::time::Duration;

use i_slint_core::accessibility::{
    AccessibilityAction, AccessibleStringProperty, SupportedAccessibilityAction,
    accessible_descendents, find_text_input, nearest_accessible_item,
};
use i_slint_core::input::FocusReason;
use i_slint_core::item_tree::{ItemTreeRc, ItemTreeRef, ItemTreeWeak};
use i_slint_core::items::{AccessibleRole, InputType, ItemRc, WindowItem};
use i_slint_core::lengths::{LogicalPoint, ScaleFactor};
use i_slint_core::window::{PopupWindowLocation, WindowInner};
use jni::objects::{GlobalRef, JIntArray, JValue};
use jni::{JNIEnv, JavaVM};
use serde_json::{Value, json};
use slint::{ComponentHandle, Timer, TimerMode};

use crate::AppWindow;
use crate::platform::android::{ACCESSIBILITY, clear_pending_exception, java_class};

/// `JavaVM*`, полученный из `AndroidApp` в `android_main`.
static VM_PTR: OnceLock<usize> = OnceLock::new();

/// Последний снимок для Java-провайдера (читается из JNI на любом потоке).
static SNAPSHOT: OnceLock<Mutex<String>> = OnceLock::new();

/// Интервал обновления снимка дерева.
const REFRESH_INTERVAL: Duration = Duration::from_millis(150);

// Виртуальный id узла: [id компонента | индекс элемента]. 16 бит индекса
// хватает на дерево одного компонента; id компонента < 0x8000, чтобы
// упакованный id оставался положительным `jint` (0 зарезервирован).
const NODE_ID_INDEX_BITS: u32 = 16;
const NODE_ID_INDEX_MASK: u32 = (1 << NODE_ID_INDEX_BITS) - 1;
const NODE_ID_COMPONENT_MASK: u32 = 0x7FFF;

pub(crate) fn set_vm(vm_ptr: *mut std::ffi::c_void) {
    let _ = VM_PTR.set(vm_ptr as usize);
}

thread_local! {
    static BRIDGE: RefCell<Option<BridgeState>> = const { RefCell::new(None) };
    /// Таймер повторной попытки установки, пока Java ещё не создала хост.
    static PENDING_INSTALL: RefCell<Option<Timer>> = const { RefCell::new(None) };
}

/// Пауза и предел попыток, если Java-хост ещё не создан (гонка с
/// `TrainChatActivity.onCreate`).
const INSTALL_RETRY: Duration = Duration::from_millis(50);
const INSTALL_RETRY_LIMIT: u32 = 100;

/// Выполняет JNI-вызовы в локальном кадре и с очисткой pending-исключения.
///
/// Поток событий Slint подключён к JVM навсегда (`attach_current_thread_permanently`),
/// а JNI не освобождает локальные ссылки такого потока автоматически: без
/// локального кадра высокочастотный опрос (`windowOriginInHost` раз в 150 мс,
/// `notifyTreeChanged`) переполнил бы local reference table.
fn with_env<T>(
    vm: &JavaVM,
    f: impl FnOnce(&mut JNIEnv<'_>) -> jni::errors::Result<T>,
) -> Result<T, String> {
    let mut env = vm
        .attach_current_thread_permanently()
        .map_err(|e| format!("attach: {e:?}"))?;
    env.with_local_frame(16, |env| -> jni::errors::Result<Result<T, String>> {
        let result = f(env);
        if clear_pending_exception(env) {
            return Ok(Err("Java-исключение".to_string()));
        }
        Ok(result.map_err(|e| format!("JNI: {e:?}")))
    })
    .map_err(|e| format!("local frame: {e:?}"))?
}

struct BridgeState {
    ui: slint::Weak<AppWindow>,
    nodes: NodeCollection,
    vm: JavaVM,
    host: GlobalRef,
    last_origin: (i32, i32),
    has_last_origin: bool,
    /// Таймер держим живым, пока мост установлен.
    _timer: Timer,
}

/// Устанавливает Java-провайдер на хост-представление. Вызывается один раз на
/// потоке событий Slint после создания `AppWindow`.
pub(crate) fn install(ui: &AppWindow) {
    match try_install(ui) {
        Ok(()) => stop_install_retry(),
        Err(reason) => {
            eprintln!("[TrainChat][a11y] мост доступности пока не установлен: {reason}");
            schedule_install_retry(ui);
        }
    }
}

/// Пока Java-хост не создан (он появляется в `onCreate` после `super.onCreate`,
/// который уже запускает поток Rust), периодически повторяем установку.
fn schedule_install_retry(ui: &AppWindow) {
    let weak = ui.as_weak();
    let attempts = Rc::new(Cell::new(0u32));
    let timer = Timer::default();
    timer.start(TimerMode::Repeated, INSTALL_RETRY, move || {
        let Some(ui) = weak.upgrade() else {
            stop_install_retry();
            return;
        };
        attempts.set(attempts.get() + 1);
        match try_install(&ui) {
            Ok(()) => stop_install_retry(),
            Err(reason) if attempts.get() >= INSTALL_RETRY_LIMIT => {
                eprintln!("[TrainChat][a11y] мост доступности не установлен: {reason}");
                stop_install_retry();
            }
            Err(_) => {}
        }
    });
    PENDING_INSTALL.with(|cell| {
        *cell.borrow_mut() = Some(timer);
    });
}

fn stop_install_retry() {
    PENDING_INSTALL.with(|cell| {
        *cell.borrow_mut() = None;
    });
}

fn try_install(ui: &AppWindow) -> Result<(), String> {
    let vm_ptr = VM_PTR
        .get()
        .copied()
        .ok_or_else(|| "JavaVM не передан".to_string())?;
    let vm = unsafe { JavaVM::from_raw(vm_ptr as *mut jni::sys::JavaVM) }
        .map_err(|e| format!("JavaVM: {e:?}"))?;
    let host = with_env(&vm, |env| -> jni::errors::Result<Option<GlobalRef>> {
        let class = java_class(env, ACCESSIBILITY)?;
        let host = env
            .call_static_method(class, "hostView", "()Landroid/view/View;", &[])?
            .l()?;
        if host.is_null() {
            return Ok(None);
        }
        Ok(Some(env.new_global_ref(&host)?))
    })?;
    let Some(host) = host else {
        return Err("host-представление ещё не создано".to_string());
    };

    let timer = Timer::default();
    timer.start(TimerMode::Repeated, REFRESH_INTERVAL, refresh_snapshot);

    BRIDGE.with(|cell| {
        *cell.borrow_mut() = Some(BridgeState {
            ui: ui.as_weak(),
            nodes: NodeCollection::new(),
            vm,
            host,
            last_origin: (0, 0),
            has_last_origin: false,
            _timer: timer,
        });
    });
    refresh_snapshot();
    Ok(())
}

/// Перестраивает снимок дерева и, если он изменился, публикует его для
/// Java-провайдера и уведомляет Accessibility Framework.
fn refresh_snapshot() {
    BRIDGE.with(|cell| {
        let Ok(mut guard) = cell.try_borrow_mut() else {
            return;
        };
        let Some(state) = guard.as_mut() else {
            return;
        };
        let Some(ui) = state.ui.upgrade() else {
            return;
        };
        let origin = window_origin_in_host(&state.vm, &state.host).unwrap_or((0, 0));
        let snapshot = state.nodes.build_snapshot(ui.window(), origin);
        let changed = {
            let slot = SNAPSHOT.get_or_init(|| Mutex::new(String::new()));
            let mut cached = slot.lock().unwrap_or_else(|poison| poison.into_inner());
            let changed = *cached != snapshot;
            if changed {
                *cached = snapshot;
            }
            changed
        };
        let origin_changed = !state.has_last_origin || state.last_origin != origin;
        if origin_changed {
            state.last_origin = origin;
            state.has_last_origin = true;
        }
        if !(changed || origin_changed) {
            return;
        }
        let _ = with_env(&state.vm, |env| {
            let class = java_class(env, ACCESSIBILITY)?;
            env.call_static_method(class, "notifyTreeChanged", "()V", &[])?;
            Ok(())
        });
    });
}

/// Текущий снимок дерева (JSON) для Java-провайдера.
pub(crate) fn snapshot_json() -> String {
    SNAPSHOT
        .get_or_init(|| Mutex::new(String::new()))
        .lock()
        .unwrap_or_else(|poison| poison.into_inner())
        .clone()
}

/// Планирует действие доступности на потоке Slint. Возвращает `true`, если
/// действие известно и поставлено в очередь.
pub(crate) fn perform_action(virtual_id: i32, action: &str, argument: &str) -> bool {
    if virtual_id <= 0
        || !matches!(
            action,
            "click" | "focus" | "setText" | "increment" | "decrement" | "expand"
        )
    {
        return false;
    }
    let action = action.to_string();
    let argument = argument.to_string();
    slint::invoke_from_event_loop(move || {
        handle_action(virtual_id as u32, &action, &argument);
    })
    .is_ok()
}

fn handle_action(virtual_id: u32, action: &str, argument: &str) {
    let handled = BRIDGE.with(|cell| {
        let Ok(mut guard) = cell.try_borrow_mut() else {
            return false;
        };
        let Some(state) = guard.as_mut() else {
            return false;
        };
        let Some(ui) = state.ui.upgrade() else {
            return false;
        };
        let Some(item) = state.nodes.item_rc_for_node_id(virtual_id) else {
            return false;
        };
        if !action_allowed(&item, action) {
            return false;
        }
        match action {
            "click" => item.accessible_action(&AccessibilityAction::Default),
            "focus" => WindowInner::from_pub(ui.window()).set_focus_item(
                &item,
                true,
                FocusReason::PointerClick,
            ),
            "setText" => {
                item.accessible_action(&AccessibilityAction::SetValue(argument.to_string().into()))
            }
            "increment" => item.accessible_action(&AccessibilityAction::Increment),
            "decrement" => item.accessible_action(&AccessibilityAction::Decrement),
            "expand" => item.accessible_action(&AccessibilityAction::Expand),
            _ => return false,
        }
        true
    });
    if handled {
        refresh_snapshot();
    }
}

fn item_enabled(item: &ItemRc) -> bool {
    item.accessible_string_property(AccessibleStringProperty::Enabled)
        .as_deref()
        != Some("false")
}

fn is_text_input_role(role: PhoneRole) -> bool {
    matches!(
        role,
        PhoneRole::TextInput
            | PhoneRole::MultilineTextInput
            | PhoneRole::NumberInput
            | PhoneRole::PasswordInput
            | PhoneRole::SearchInput
    )
}

/// Проверяет, разрешено ли действие для узла в его текущем состоянии: то же
/// условие, по которому действие попадает в `actions` снимка. Защищает от
/// вызова отключённых элементов (у них `accessible-enabled: false`) и
/// устаревших/неизвестных узлов.
fn action_allowed(item: &ItemRc, action: &str) -> bool {
    if !item_enabled(item) {
        return false;
    }
    let role = phone_role(item.accessible_role(), item);
    let supported = item.supported_accessibility_actions();
    match action {
        "click" => {
            let read_only = item
                .accessible_string_property(AccessibleStringProperty::ReadOnly)
                .as_deref()
                == Some("true");
            supported.contains(SupportedAccessibilityAction::Default)
                || (is_text_input_role(role) && !read_only)
        }
        "focus" => role.is_focusable(),
        "setText" => supported.contains(SupportedAccessibilityAction::SetValue),
        "increment" => supported.contains(SupportedAccessibilityAction::Increment),
        "decrement" => supported.contains(SupportedAccessibilityAction::Decrement),
        "expand" => supported.contains(SupportedAccessibilityAction::Expand),
        _ => false,
    }
}

/// Смещение начала окна относительно хост-представления: координаты Slint
/// заданы от окна, а границы узлов Android — от хоста.
fn window_origin_in_host(vm: &JavaVM, host: &GlobalRef) -> Result<(i32, i32), String> {
    with_env(vm, |env| {
        let class = java_class(env, ACCESSIBILITY)?;
        let value = env
            .call_static_method(
                class,
                "windowOriginInHost",
                "(Landroid/view/View;)[I",
                &[JValue::Object(host.as_obj())],
            )?
            .l()?;
        let array = unsafe { JIntArray::from_raw(value.into_raw()) };
        let mut out = [0i32; 2];
        env.get_int_array_region(&array, 0, &mut out)?;
        Ok((out[0], out[1]))
    })
}

fn encode_node_id(component_id: u32, index: u32) -> u32 {
    debug_assert!(component_id <= NODE_ID_COMPONENT_MASK);
    (component_id << NODE_ID_INDEX_BITS) | (index & NODE_ID_INDEX_MASK)
}

fn decode_node_id(id: u32) -> (u32, u32) {
    (id >> NODE_ID_INDEX_BITS, id & NODE_ID_INDEX_MASK)
}

struct AccessiblePopup {
    parent_node: u32,
    component: ItemTreeRc,
    location: LogicalPoint,
}

struct BuildContext<'a> {
    popups: &'a [AccessiblePopup],
    scale: ScaleFactor,
    window_position: LogicalPoint,
    origin: (i32, i32),
}

struct NodeCollection {
    next_component_id: u32,
    free_component_ids: Vec<u32>,
    component_ids: HashMap<NonNull<u8>, u32>,
    components_by_id: HashMap<u32, ItemTreeWeak>,
    /// Виртуальные id, присутствующие в последнем опубликованном снимке.
    /// Действия по устаревшим id (в том числе после переиспользования id
    /// компонента) отклоняются до создания `ItemRc`.
    valid_node_ids: HashSet<u32>,
    root_node_id: u32,
}

impl NodeCollection {
    fn new() -> Self {
        Self {
            next_component_id: 1,
            free_component_ids: Vec::new(),
            component_ids: HashMap::new(),
            components_by_id: HashMap::new(),
            valid_node_ids: HashSet::new(),
            root_node_id: 0,
        }
    }

    fn item_rc_for_node_id(&self, id: u32) -> Option<ItemRc> {
        if !self.valid_node_ids.contains(&id) {
            return None;
        }
        let (component_id, index) = decode_node_id(id);
        let component = self.components_by_id.get(&component_id)?.upgrade()?;
        Some(ItemRc::new(component, index))
    }

    fn allocate_component_id(&mut self) -> Option<u32> {
        if let Some(id) = self.free_component_ids.pop() {
            return Some(id);
        }
        if self.next_component_id > NODE_ID_COMPONENT_MASK {
            return None;
        }
        let id = self.next_component_id;
        self.next_component_id += 1;
        Some(id)
    }

    /// Возвращает виртуальный id элемента или `None`, если он не помещается в
    /// id (индекс > 16 бит или исчерпаны id компонентов) — узел тогда
    /// пропускается, а не получает совпадающий id.
    fn node_id_for_item(&mut self, item: &ItemRc) -> Option<u32> {
        let index = item.index();
        if index > NODE_ID_INDEX_MASK {
            return None;
        }
        let component = item.item_tree();
        let ptr = ItemTreeRef::as_ptr(ItemTreeRc::borrow(component));
        let existing = self.component_ids.get(&ptr).copied();
        let component_id = match existing {
            Some(id)
                if self
                    .components_by_id
                    .get(&id)
                    .is_some_and(|weak| weak.upgrade().is_some()) =>
            {
                id
            }
            existing => {
                if let Some(id) = existing {
                    // Адрес ItemTree переиспользован новым компонентом.
                    self.component_ids.remove(&ptr);
                    self.components_by_id.remove(&id);
                    if !self.free_component_ids.contains(&id) {
                        self.free_component_ids.push(id);
                    }
                }
                let id = self.allocate_component_id()?;
                self.component_ids.insert(ptr, id);
                self.components_by_id
                    .insert(id, ItemTreeRc::downgrade(component));
                id
            }
        };
        Some(encode_node_id(component_id, index))
    }

    /// Удаляет компоненты, которые уже уничтожены (их ItemTreeWeak не
    /// поднимается), и возвращает их id в пул свободных.
    fn forget_dead_components(&mut self) {
        let dead: Vec<(NonNull<u8>, u32)> = self
            .component_ids
            .iter()
            .filter_map(|(ptr, id)| {
                self.components_by_id
                    .get(id)
                    .is_none_or(|weak| weak.upgrade().is_none())
                    .then_some((*ptr, *id))
            })
            .collect();
        for (ptr, id) in dead {
            self.component_ids.remove(&ptr);
            self.components_by_id.remove(&id);
            if !self.free_component_ids.contains(&id) {
                self.free_component_ids.push(id);
            }
        }
    }

    fn build_snapshot(&mut self, window: &slint::Window, origin: (i32, i32)) -> String {
        let window_inner = WindowInner::from_pub(window);
        window_inner.ensure_tree_instantiated();
        self.forget_dead_components();
        self.valid_node_ids.clear();
        let Some(component) = window_inner.try_component() else {
            return json!({"root": 0, "focus": 0, "nodes": []}).to_string();
        };
        let root_item = ItemRc::new_root(component);
        let Some(root_id) = self.node_id_for_item(&root_item) else {
            return json!({"root": 0, "focus": 0, "nodes": []}).to_string();
        };

        let popups: Vec<AccessiblePopup> = window_inner
            .active_popups()
            .iter()
            .filter_map(|popup| {
                let PopupWindowLocation::ChildWindow(location) = popup.location else {
                    return None;
                };
                let parent = nearest_accessible_item(popup.parent_item.upgrade()?);
                let parent_node = if parent.is_accessible() {
                    self.node_id_for_item(&parent).unwrap_or(root_id)
                } else {
                    root_id
                };
                Some(AccessiblePopup {
                    parent_node,
                    component: popup.component.clone(),
                    location,
                })
            })
            .collect();

        let scale = ScaleFactor::new(window.scale_factor());
        let mut nodes = Vec::new();
        let context = BuildContext {
            popups: &popups,
            scale,
            window_position: LogicalPoint::default(),
            origin,
        };
        let root = self
            .build_node(&root_item, -1, &mut nodes, &context)
            .unwrap_or(0);
        self.root_node_id = root;
        let focus = self.focused_node(window_inner);
        json!({
            "root": root,
            "focus": focus,
            "nodes": nodes,
        })
        .to_string()
    }

    fn build_node(
        &mut self,
        item: &ItemRc,
        parent: i32,
        nodes: &mut Vec<Value>,
        context: &BuildContext<'_>,
    ) -> Option<u32> {
        let id = self.node_id_for_item(item)?;
        self.valid_node_ids.insert(id);
        let mut children: Vec<u32> = accessible_descendents(item)
            .filter_map(|child| self.build_node(&child, id as i32, nodes, context))
            .collect();
        for popup in context
            .popups
            .iter()
            .filter(|popup| popup.parent_node == id)
        {
            let popup_root = ItemRc::new_root(popup.component.clone());
            let popup_context = BuildContext {
                popups: context.popups,
                scale: context.scale,
                window_position: popup.location,
                origin: context.origin,
            };
            if let Some(popup_id) = self.build_node(&popup_root, id as i32, nodes, &popup_context) {
                children.push(popup_id);
            }
        }
        nodes.push(build_node_json(item, id, parent, &children, context));
        Some(id)
    }

    fn focused_node(&mut self, window_inner: &WindowInner) -> u32 {
        if !window_inner.active() {
            return 0;
        }
        let Some(focused) = window_inner.focus_item.borrow().upgrade() else {
            return 0;
        };
        let item = nearest_accessible_item(focused);
        self.node_id_for_item(&item).unwrap_or(0)
    }
}

fn build_node_json(
    item: &ItemRc,
    id: u32,
    parent: i32,
    children: &[u32],
    context: &BuildContext<'_>,
) -> Value {
    let scale = context.scale;
    let window_position = context.window_position;
    let origin = context.origin;
    let string_prop = |property: AccessibleStringProperty| {
        item.accessible_string_property(property)
            .map(|value| value.to_string())
    };
    let is_true =
        |property: AccessibleStringProperty| string_prop(property).as_deref() == Some("true");

    let (role, label) = if let Some(window_item) = item.downcast::<WindowItem>() {
        (
            PhoneRole::Window,
            Some(window_item.as_pin_ref().title().to_string()),
        )
    } else {
        (
            phone_role(item.accessible_role(), item),
            string_prop(AccessibleStringProperty::Label),
        )
    };

    let geometry = item.geometry();
    let absolute = item.map_to_window(geometry.origin) + window_position.to_vector();
    let physical_origin = (absolute * scale).cast::<f64>();
    let physical_size = (geometry.size * scale).cast::<f64>();
    let x0 = (physical_origin.x + f64::from(origin.0)).round() as i64;
    let y0 = (physical_origin.y + f64::from(origin.1)).round() as i64;
    let x1 = x0 + physical_size.width.round() as i64;
    let y1 = y0 + physical_size.height.round() as i64;

    let enabled = item_enabled(item);
    let visible = item.is_visible();
    let supported = item.supported_accessibility_actions();
    let text_input = is_text_input_role(role);
    let checkable = is_true(AccessibleStringProperty::Checkable);
    let checked = checkable && is_true(AccessibleStringProperty::Checked);
    let read_only = is_true(AccessibleStringProperty::ReadOnly);
    let editable = text_input && !read_only;
    let clickable =
        enabled && (supported.contains(SupportedAccessibilityAction::Default) || editable);
    let focusable = enabled && role.is_focusable();
    let value = string_prop(AccessibleStringProperty::Value);
    let placeholder = string_prop(AccessibleStringProperty::PlaceholderText);
    let resource_id = string_prop(AccessibleStringProperty::Id).unwrap_or_default();
    let description = string_prop(AccessibleStringProperty::Description).unwrap_or_default();

    let mut actions: Vec<&'static str> = Vec::new();
    if clickable {
        actions.push("click");
    }
    if focusable {
        actions.push("focus");
    }
    if enabled && supported.contains(SupportedAccessibilityAction::SetValue) {
        actions.push("setText");
    }
    if enabled && supported.contains(SupportedAccessibilityAction::Increment) {
        actions.push("increment");
    }
    if enabled && supported.contains(SupportedAccessibilityAction::Decrement) {
        actions.push("decrement");
    }
    if enabled && supported.contains(SupportedAccessibilityAction::Expand) {
        actions.push("expand");
    }

    json!({
        "id": id,
        "parent": parent,
        "children": children,
        "className": role.class_name(),
        "label": label.unwrap_or_default(),
        "description": description,
        "text": if text_input { value.unwrap_or_default() } else { String::new() },
        "hint": placeholder.unwrap_or_default(),
        "bounds": [x0, y0, x1, y1],
        "visible": visible,
        "enabled": enabled,
        "clickable": clickable,
        "focusable": focusable,
        "checkable": checkable,
        "checked": checked,
        "editable": editable,
        "password": role == PhoneRole::PasswordInput,
        "selected": is_true(AccessibleStringProperty::ItemSelectable)
            && is_true(AccessibleStringProperty::ItemSelected),
        "resourceId": resource_id,
        "actions": actions,
    })
}

/// Роли, которые нужны Android-провайдеру.
#[derive(Clone, Copy, PartialEq, Eq)]
enum PhoneRole {
    Window,
    Button,
    CheckBox,
    Switch,
    Slider,
    TextInput,
    MultilineTextInput,
    NumberInput,
    PasswordInput,
    SearchInput,
    Label,
    Image,
    Progress,
    Unknown,
}

impl PhoneRole {
    fn class_name(self) -> &'static str {
        match self {
            PhoneRole::Window => "android.view.ViewGroup",
            PhoneRole::Button => "android.widget.Button",
            PhoneRole::CheckBox => "android.widget.CheckBox",
            PhoneRole::Switch => "android.widget.Switch",
            PhoneRole::Slider => "android.widget.SeekBar",
            PhoneRole::TextInput
            | PhoneRole::MultilineTextInput
            | PhoneRole::NumberInput
            | PhoneRole::PasswordInput
            | PhoneRole::SearchInput => "android.widget.EditText",
            PhoneRole::Label => "android.widget.TextView",
            PhoneRole::Image => "android.widget.ImageView",
            PhoneRole::Progress => "android.widget.ProgressBar",
            PhoneRole::Unknown => "android.view.View",
        }
    }

    fn is_focusable(self) -> bool {
        matches!(
            self,
            PhoneRole::Button
                | PhoneRole::CheckBox
                | PhoneRole::Switch
                | PhoneRole::Slider
                | PhoneRole::TextInput
                | PhoneRole::MultilineTextInput
                | PhoneRole::NumberInput
                | PhoneRole::PasswordInput
                | PhoneRole::SearchInput
        )
    }
}

fn phone_role(role: AccessibleRole, item: &ItemRc) -> PhoneRole {
    match role {
        AccessibleRole::Button => PhoneRole::Button,
        AccessibleRole::Checkbox => PhoneRole::CheckBox,
        AccessibleRole::Switch => PhoneRole::Switch,
        AccessibleRole::Slider => PhoneRole::Slider,
        AccessibleRole::ProgressIndicator => PhoneRole::Progress,
        AccessibleRole::Text => PhoneRole::Label,
        AccessibleRole::Image => PhoneRole::Image,
        AccessibleRole::TextInput => {
            let Some(text_input) = find_text_input(item) else {
                return PhoneRole::TextInput;
            };
            if !text_input.single_line.get_internal() {
                PhoneRole::MultilineTextInput
            } else {
                match text_input.input_type.get_internal() {
                    InputType::Decimal | InputType::Number => PhoneRole::NumberInput,
                    InputType::Password => PhoneRole::PasswordInput,
                    InputType::Search => PhoneRole::SearchInput,
                    _ => PhoneRole::TextInput,
                }
            }
        }
        _ => PhoneRole::Unknown,
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn node_id_roundtrips_component_and_item_index() {
        for (component_id, index) in [(1u32, 0u32), (7, 0xABCD), (0x7FFF, 0xFFFF)] {
            let id = encode_node_id(component_id, index);
            assert!(id > 0);
            assert_eq!(decode_node_id(id), (component_id, index));
        }
        assert!(NodeCollection::new().item_rc_for_node_id(1).is_none());
    }

    #[test]
    fn component_ids_are_bounded_and_recycled() {
        let mut nodes = NodeCollection::new();
        nodes.next_component_id = NODE_ID_COMPONENT_MASK + 1;
        assert!(nodes.allocate_component_id().is_none());
        nodes.free_component_ids.push(7);
        assert_eq!(nodes.allocate_component_id(), Some(7));
        assert!(nodes.allocate_component_id().is_none());
    }

    #[test]
    fn node_index_must_fit_into_id_bits() {
        assert_eq!(NODE_ID_INDEX_MASK, 0xFFFF);
        let id = encode_node_id(NODE_ID_COMPONENT_MASK, NODE_ID_INDEX_MASK);
        assert!(id > 0);
        assert_eq!(
            decode_node_id(id),
            (NODE_ID_COMPONENT_MASK, NODE_ID_INDEX_MASK)
        );
    }

    #[test]
    fn phone_roles_have_android_classes_and_focusability() {
        assert_eq!(PhoneRole::Button.class_name(), "android.widget.Button");
        assert_eq!(PhoneRole::TextInput.class_name(), "android.widget.EditText");
        assert_eq!(PhoneRole::Label.class_name(), "android.widget.TextView");
        assert_eq!(PhoneRole::Switch.class_name(), "android.widget.Switch");
        assert!(PhoneRole::Button.is_focusable());
        assert!(PhoneRole::TextInput.is_focusable());
        assert!(!PhoneRole::Label.is_focusable());
    }
}
