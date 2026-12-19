/** Locale-owned sandbox approval text; audit inputs remain verbatim. */
/** English escalation messages. */
export const en = {
    escalation: (mode, justification) => `Allow this operation with ${mode} permissions: ${justification}`,
    escalationIn: (mode, host, directory, justification) => `Allow this operation on ${host} in ${directory} with ${mode} permissions: ${justification}`,
};
/** Chinese escalation messages. */
export const zh = {
    escalation: (mode, justification) => `允许本次操作使用 ${mode} 权限：${justification}`,
    escalationIn: (mode, host, directory, justification) => `允许本次操作在 ${host} 的 ${directory} 中使用 ${mode} 权限：${justification}`,
};
/** Japanese escalation messages. */
export const ja = {
    escalation: (mode, justification) => `${mode} 権限でこの操作を許可します：${justification}`,
    escalationIn: (mode, host, directory, justification) => `${mode} 権限で ${host} の ${directory} におけるこの操作を許可します：${justification}`,
};
/** Spanish dictionary, checked against the English keys. */
export const es = {
    escalation: (mode, justification) => `Permitir esta operación con permisos ${mode}: ${justification}`,
    escalationIn: (mode, host, directory, justification) => `Permitir esta operación en ${host} dentro de ${directory} con permisos ${mode}: ${justification}`,
};
/** French dictionary, checked against the English keys. */
export const fr = {
    escalation: (mode, justification) => `Autoriser cette opération avec les permissions ${mode} : ${justification}`,
    escalationIn: (mode, host, directory, justification) => `Autoriser cette opération sur ${host} dans ${directory} avec les permissions ${mode} : ${justification}`,
};
/** German dictionary, checked against the English keys. */
export const de = {
    escalation: (mode, justification) => `Diesen Vorgang mit ${mode}-Berechtigungen zulassen: ${justification}`,
    escalationIn: (mode, host, directory, justification) => `Diesen Vorgang auf ${host} in ${directory} mit ${mode}-Berechtigungen zulassen: ${justification}`,
};
/** Russian dictionary, checked against the English keys. */
export const ru = {
    escalation: (mode, justification) => `Разрешить эту операцию с правами ${mode}: ${justification}`,
    escalationIn: (mode, host, directory, justification) => `Разрешить эту операцию на ${host} в ${directory} с правами ${mode}: ${justification}`,
};
/** Portuguese dictionary, checked against the English keys. */
export const pt = {
    escalation: (mode, justification) => `Permitir esta operação com permissões ${mode}: ${justification}`,
    escalationIn: (mode, host, directory, justification) => `Permitir esta operação em ${host} dentro de ${directory} com permissões ${mode}: ${justification}`,
};
/**
 * Build translations for the existing Client localized-text resolver.
 * @param mode - requested sandbox mode.
 * @param justification - raw model justification, preserved in every translation.
 * @param host - the execution host the call runs on, named in every translation; absent for this host.
 * @returns localized approval text.
 */
export function escalationDisplayReason(mode, justification, host) {
    const text = (locale) => host === undefined
        ? locale.escalation(mode, justification)
        : locale.escalationIn(mode, host.name, host.directory, justification);
    return { en: text(en), zh: text(zh), ja: text(ja), es: text(es), fr: text(fr), de: text(de), ru: text(ru), pt: text(pt) };
}
//# sourceMappingURL=locales.js.map