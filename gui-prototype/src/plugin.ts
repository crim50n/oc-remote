// Built-ins have separate declarations and renderer entries upstream. This packaging adapter joins them
// into a checked CommonJS window bundle; it does not implement Plugin.define or plugin rendering.
import { Plugin } from '@opencode/plugin/gui'
import definition from '../vendor/packages/gui-plugins/src/context/index'
import setup from '../vendor/packages/gui-plugins/src/context/renderer'
export default Plugin.define({ ...definition, setup })
