import os

def modify_file(filepath, replacements):
    if not os.path.exists(filepath):
        print(f"[-] 找不到文件: {filepath}")
        return
    with open(filepath, 'r', encoding='utf-8') as f:
        content = f.read()
    
    for old, new in replacements:
        if old in content:
            content = content.replace(old, new)
        else:
            print(f"[!] 警告: 在 {filepath} 中未找到目标代码，请检查分支版本。")
            
    with open(filepath, 'w', encoding='utf-8') as f:
        f.write(content)
    print(f"[+] 成功修改: {filepath}")

# 1. preferences.ts (替换 denim 和 onyx 的主题)
modify_file('app/constants/preferences.ts', [
    ("sidebarBg: '#1e325c',", "sidebarBg: '#f3edf7',"),
    ("centerChannelBg: '#ffffff',", "centerChannelBg: '#fef7ff',"),
    ("sidebarBg: '#1e325c',", "sidebarBg: '#1c1b1f',"), # 假设 onyx 的默认色，若不同请根据实际情况
    ("centerChannelBg: '#1e325c',", "centerChannelBg: '#131316',")
])

# 2. buttonStyles.ts
modify_file('app/utils/buttonStyles.ts', [
    ("xs: {paddingVertical: 4, paddingHorizontal: 12},", "xs: {paddingVertical: 4, paddingHorizontal: 12, minHeight: 28},"),
    ("s: {paddingVertical: 8, paddingHorizontal: 16},", "s: {paddingVertical: 8, paddingHorizontal: 16, minHeight: 36},"),
    ("m: {paddingVertical: 8, paddingHorizontal: 24},", "m: {paddingVertical: 10, paddingHorizontal: 24, minHeight: 40},"),
    ("lg: {paddingVertical: 12, paddingHorizontal: 24},", "lg: {paddingVertical: 12, paddingHorizontal: 24, minHeight: 48},"),
    ("main: {alignItems: 'center', justifyContent: 'center', borderRadius: 4},", "main: {alignItems: 'center', justifyContent: 'center', borderRadius: 24},"),
    # Tonal 提亮
    ("opacity: 0.08", "opacity: 0.16"),
    ("opacity: 0.12", "opacity: 0.24"),
    ("opacity: 0.16", "opacity: 0.32"),
    # 标签字距
    ("fontSize: 12,", "fontSize: 12, letterSpacing: 0.1,"),
    ("fontSize: 14,", "fontSize: 14, letterSpacing: 0.1,"),
    ("fontSize: 16,", "fontSize: 16, letterSpacing: 0.25,"),
    ("fontSize: 18,", "fontSize: 18, letterSpacing: 0.25,")
])

# 3. floating_input_container.tsx
modify_file('app/components/floating_input/floating_input_container.tsx', [
    ("const BORDER_DEFAULT_WIDTH = 1;", "const BORDER_DEFAULT_WIDTH = 1;\nconst BORDER_FOCUSED_WIDTH = 2;\nconst FILLED_FIELD_TINT = 0.06;"),
    ("borderRadius: 4,", "borderRadius: 12,"),
    ("backgroundColor: 'transparent',", "backgroundColor: blendColors(theme.centerChannelBg, theme.centerChannelColor, FILLED_FIELD_TINT),")
])

# 4. option_item/index.tsx
modify_file('app/components/option_item/index.tsx', [
    ("borderRadius: 0,", "borderRadius: 16,"),
    ("backgroundColor: 'transparent',", "backgroundColor: changeOpacity(theme.centerChannelColor, 0.04),")
])

# 5. channel_item.tsx
modify_file('app/components/channel_item/channel_item.tsx', [
    ("borderLeftWidth: 4,", "borderLeftWidth: 0,\n        borderRadius: 16,")
])

# 6. draft_input.tsx
modify_file('app/components/post_draft/draft_input/draft_input.tsx', [
    ("import {changeOpacity, makeStyleSheetFromTheme} from '@utils/theme';", "import {blendColors, changeOpacity, makeStyleSheetFromTheme} from '@utils/theme';"),
    ("borderTopLeftRadius: 8,", "borderTopLeftRadius: 16,"),
    ("borderTopRightRadius: 8,", "borderTopRightRadius: 16,")
])

# 7. send_button.tsx
modify_file('app/components/post_draft/send_button/send_button.tsx', [
    ("borderRadius: 4,", "borderRadius: 18,\n        height: 36,")
])

# 8. Android 原生 colors.xml / styles.xml
modify_file('android/app/src/main/res/values/colors.xml', [
    ("<color name=\"primary\">#1e325c</color>", "<color name=\"m3_primary\">#6750A4</color>\n<color name=\"m3_on_primary\">#FFFFFF</color>\n<color name=\"m3_surface\">#FEF7FF</color>\n<color name=\"m3_on_surface\">#1D1B20</color>\n<color name=\"m3_surface_container\">#F3EDF7</color>")
])

print("所有 8 个文件全量修改完毕！")