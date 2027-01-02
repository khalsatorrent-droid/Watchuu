<div align="center">

# 🎬 Watchuu

### One short code. A whole shelf of CloudStream extensions. 🍿

[![Build](https://github.com/khalsatorrent-droid/Watchuu/actions/workflows/build.yml/badge.svg)](https://github.com/khalsatorrent-droid/Watchuu/actions/workflows/build.yml)
[![CloudStream](https://img.shields.io/badge/CloudStream-repository-blueviolet)](https://github.com/recloudstream/cloudstream)

**33 extensions** · movies · TV · anime · short dramas · music · live TV

</div>

---

## 🤔 What is this?

[CloudStream](https://github.com/recloudstream/cloudstream) 📺 is a video app that starts out empty. **Extensions** are small add-ons that teach it how to use a website.

Watchuu is a **shelf full of those extensions**. 🛒 Add the shelf once, then take only what you like.

> ⚠️ This isn't an app. You need CloudStream first.

---

## 🚀 Add it to CloudStream

1. 📲 Open **CloudStream**, then **Settings → Extensions → Add repository**.
2. ⌨️ Type this short code as the repository address:

   ```
   watchuu
   ```

3. 🧩 Open **Watchuu** in the list and install the extensions you want.

🎉 That's it! Go back to the home screen and pick one of your new extensions.

<details>
<summary>🔗 Short code not working? Use the full link</summary>

```
https://raw.githubusercontent.com/khalsatorrent-droid/Watchuu/main/repo.json
```

</details>

> 🌉 **Using [CNCVerse Bridge](https://github.com/khalsatorrent-droid/CNCVerse-Bridge)?** Watchuu is already in its **Extensions** tab. Nothing to paste.

---

## 🧺 What's on the shelf?

| | Type | How many |
|:-:|---|:-:|
| 🎬 | Movies | 18 |
| 📺 | TV series | 19 |
| 🎌 | Anime | 15 |
| 🎞️ | Short and Asian dramas | 7 |
| 🎵 | Music | 3 |
| 📡 | Live TV | 2 |
| 🧹 | Tools (Popup Blocker) | 1 |

Some extensions do more than one job, so these add up to more than 33. Most are in English, and a few are in Hindi.

🔞 **Looking for the adult extensions?** They moved to their own repository, [WatchuuXXX](https://github.com/khalsatorrent-droid/watchuuxxx). If you installed any from here, remove them and install them again from there, because updates only arrive there now.

**Sharing your device with children?** Ramenflix is an anime extension, but its site also has some 18+ titles, so it is marked NSFW. Nothing is installed unless you choose it.

---

## 💡 Good to know

- 🔄 **Updates come by themselves** when something is fixed.
- ⚙️ **Some extensions have settings**, such as a sign-in or a region. Look for the gear next to the extension.
- 🚫 **Popup Blocker** closes the donation popups other extensions open. It works as soon as it is installed; add your own words, or go back to the prebuilt ones, from its settings (the gear). Cloudflare checks always stay open.
- 🎵 **Music extensions** appear in CloudStream like any other extension.

---

## 🆘 Something's not working?

| Problem | Try this |
|---|---|
| ⌨️ The short code isn't accepted | Check the spelling: `watchuu`, with two u's at the end. Or use the full link |
| 📭 An extension is empty | The website may be down or changed. Update the extension, or try later |
| 🛡️ It's stuck on a check | Open the extension's settings and look for a Cloudflare option |
| ▶️ A video won't play | Pick another source from the list |
| 🌐 Nothing loads at all | Your internet provider may block the site. Check your connection first |

Still broken? [Open an issue](https://github.com/khalsatorrent-droid/Watchuu/issues) 🐞 with the **extension's name** and **what you tapped**.

---

## 📖 Tiny dictionary

- **Extension** 🧩: an add-on that teaches CloudStream one website
- **Repository** 🛒: a shelf of extensions you add with one short code
- **Source** ▶️: one of the places a video can play from
- **NSFW** 🔞: for adults only

---

## 🤓 For developers

<details>
<summary><b>How it's built</b></summary>

Pushes to `main` trigger the [GitHub Actions](.github/workflows/build.yml) workflow, which compiles
every module and publishes the `.cs3` files and `plugins.json` to the [`builds`](../../tree/builds)
branch.

To build locally (JDK 17 + Android SDK):

```bash
./gradlew make makePluginsJson
```

</details>

<details>
<summary><b>Add a new extension</b></summary>

1. Copy an existing module folder and rename it.
2. Edit its `build.gradle.kts` (version, description, tvTypes, iconUrl).
3. Write a `Plugin` and a `MainAPI` class.
4. Push — `settings.gradle.kts` picks up any folder with a `build.gradle.kts`.

**Before writing a provider**, capture the site with
[CS3-Extension-Builder](https://github.com/khalsatorrent-droid/CS3-Extension-Builder): it records the
real requests, the rendered DOM, and the whole response bodies, then generates a starting module.

Three habits that save a lot of time:

- If a sibling module for a similar site already works, read it first and copy its approach. Several
  bugs here came from treating a new site as an unknown when a working pattern was sitting in the same
  repository.
- Prefer the app's own machinery over hand-rolled parsing. Cloudstream already ships extractors for
  most embed hosts, and a site's own player config usually states the real stream URL rather than
  something you have to reconstruct.
- When a site refuses a plain HTTP client but works in a browser, the request has to be made the way
  the browser makes it. Keep a step-by-step log inside the module's settings so the next failure can
  be read off the screen instead of guessed at.

</details>

---

## ⚖️ The serious bit

- 📦 **No videos are stored here.** This repository only holds code. What you see comes from other websites.
- 🚫 **Those websites aren't ours.** We don't run or endorse them, and we can't promise they're legal, safe or working.
- 🙋 **You're responsible for how you use it.** Follow the law where you live, and only watch or listen to what you have the right to.
- 🛠️ **No warranty.** It's provided as it is.
- ©️ **Own something shown on one of those websites?** Please contact that website, because we can't remove content from it.

<div align="center">

Made with ❤️ by [khalsatorrent-droid](https://github.com/khalsatorrent-droid)

</div>
