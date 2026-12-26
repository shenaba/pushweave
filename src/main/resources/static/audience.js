// The server resolves recipients for both preview and delivery. The browser only collects filters.
const fields = {
  users: ['users'],
  matched: ['companyId', 'deptIds', 'postIds', 'roleIds', 'permissions', 'users'],
  company: ['companyId']
}

export function audiencePicker({ t, request, changed, fail }) {
  const root = document.getElementById('audience')
  const criteria = document.getElementById('criteria')
  const preview = document.getElementById('preview')
  const tabs = root.querySelectorAll('[data-scope]')
  const dialog = document.getElementById('broadcast')
  const selections = new Map()
  let scope = 'users'
  let current
  let options
  let target
  let status
  let revision = 0
  let timer

  function choice(field, value) {
    let selected = selections.get(field) || new Set()
    if (selected.has(value)) selected.delete(value)
    else if (field === 'companyId') selected = new Set([value])
    else selected.add(value)
    if (selected.size) selections.set(field, selected)
    else selections.delete(field)
    check()
  }

  function filters() {
    const data = {}
    for (const [name, values] of selections) {
      data[name] = name === 'companyId' ? [...values][0] : [...values]
    }
    return data
  }

  function valuesFor(field) {
    const group = document.createElement('div')
    group.className = 'criterion'
    group.dataset.field = field
    group.setAttribute('role', 'group')
    group.setAttribute('aria-label', t(field))
    const label = document.createElement('span')
    label.textContent = t(field)
    const pick = document.createElement('div')
    const list = document.createElement('div')
    list.className = 'picks'
    const values = options[field]
    const search = document.createElement('input')
    search.type = 'search'
    search.placeholder = t('find') + ' · ' + t(field)
    search.setAttribute('aria-label', search.placeholder)
    if (values.length > 8) pick.append(search)
    pick.append(list)
    group.append(label, pick)

    function show() {
      const query = search.value.trim().toLowerCase()
      const selected = selections.get(field)
      // Keep active filters visible when searching a large directory.
      const visible = values.length <= 8 ? values : [...(selected || []),
        ...values.filter(value => !selected?.has(value) && value.toLowerCase().includes(query)).slice(0, 50)]
      list.replaceChildren()
      for (const value of visible) {
        const button = document.createElement('button')
        button.type = 'button'
        button.textContent = value
        button.title = value
        button.setAttribute('aria-pressed', String(!!selected?.has(value)))
        button.onclick = () => {
          choice(field, value)
          if (values.length > 8) {
            show()
            Array.from(list.children).find(el => el.textContent === value)?.focus({ preventScroll: true })
          } else {
            for (const option of list.children) {
              option.setAttribute('aria-pressed', String(!!selections.get(field)?.has(option.textContent)))
            }
          }
        }
        list.append(button)
      }
      if (!visible.length) list.textContent = t('noValues')
    }
    search.oninput = show
    search.onkeydown = event => {
      // Pressing Enter in a filter must never publish the current selection.
      if (event.key === 'Enter') event.preventDefault()
    }
    show()
    return group
  }

  function render() {
    for (const tab of tabs) tab.setAttribute('aria-pressed', String(tab.dataset.scope === scope))
    criteria.replaceChildren()
    if (options) {
      for (const field of fields[scope]) criteria.append(valuesFor(field))
      if (scope === 'matched') {
        const hint = document.createElement('small')
        hint.textContent = t('groupHint')
        criteria.append(hint)
      }
    }
    summary()
  }

  function summary() {
    preview.replaceChildren()
    preview.className = target ? 'matches' : ''
    if (target) {
      const count = document.createElement('strong')
      count.textContent = t('matchedCount').replace('{n}', target.recipients)
      const names = document.createElement('span')
      names.textContent = target.users.join(', ') + (target.recipients > target.users.length ? ' · ' + t('first20') : '')
      preview.append(count, names)
    } else {
      preview.append(t(status || 'connectFirst'))
    }
    if (options || status === 'listFailed') {
      const reset = document.createElement('button')
      reset.type = 'button'
      reset.textContent = t(status === 'listFailed' ? 'retry' : 'reset')
      reset.onclick = () => {
        if (status === 'listFailed') {
          if (options) check()
          else load(current)
        } else {
          selections.clear()
          check()
          render()
        }
      }
      preview.append(reset)
    }
  }

  function api(action, data) {
    const demo = current.mode === 'demo'
    return request((demo ? 'playground' : 'message') + '/send/' + action,
      demo ? current.token : current.admin, data, current.abort.signal)
  }

  function check() {
    const version = ++revision
    clearTimeout(timer)
    target = null
    const filtersNow = filters()
    const hasFilter = Object.keys(filtersNow).some(key => key !== 'companyId')
    if (!selections.size || (scope === 'matched' && !hasFilter)) {
      status = {users: 'chooseUsers', matched: 'chooseGroup', company: 'chooseCompany'}[scope]
    } else {
      status = 'loadingPreview'
      timer = setTimeout(async () => {
        try {
          const { data } = await api('preview/' + scope, filtersNow)
          if (version !== revision) return
          if (data.recipients) target = { ...data, scope, filters: filtersNow }
          else status = 'noMatch'
        } catch (problem) {
          if (version !== revision) return
          status = 'listFailed'
          if (problem.message === 'denied') return fail(current, problem)
        }
        summary()
        changed()
      }, 100)
    }
    summary()
    changed()
  }

  function clear() {
    revision++
    clearTimeout(timer)
    dialog.close()
    current = options = target = status = null
    selections.clear()
    render()
  }

  async function load(session) {
    clear()
    if (session.mode === 'jwt') {
      status = 'jwtOnly'
      summary()
      return
    }
    current = session
    status = 'loadingOptions'
    summary()
    try {
      const { data } = await api('options')
      if (session !== current) return
      options = data
      if (scope === 'users' && options.users.includes(session.userId)) {
        selections.set('users', new Set([session.userId]))
      }
      check()
      render()
    } catch (problem) {
      if (session !== current) return
      if (problem.message === 'denied') return fail(session, problem)
      status = 'listFailed'
      summary()
    }
  }

  for (const tab of tabs) {
    tab.onclick = () => {
      if (tab.dataset.scope === scope) return
      scope = tab.dataset.scope
      selections.clear()
      if (options) check()
      render()
    }
  }

  function confirmCompany(title) {
    const params = { title, company: target.filters.companyId, n: target.recipients }
    document.getElementById('broadcastDetails').textContent =
      t('broadcastDetails').replace(/\{(title|company|n)\}/g, (_, key) => params[key])
    dialog.returnValue = ''
    return new Promise(resolve => {
      dialog.onclose = () => resolve(dialog.returnValue === 'confirmed')
      dialog.showModal()
    })
  }
  document.getElementById('cancelBroadcast').onclick = () => dialog.close()
  document.getElementById('confirmBroadcast').onclick = () => dialog.close('confirmed')

  return { load, clear, render, confirmCompany, get target() { return target } }
}
