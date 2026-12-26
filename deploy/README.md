# Gluttony на ruccola.site

Установка для Debian 13 amd64, Nginx и systemd. Архив содержит JAR, yt-dlp, FFmpeg и настройки.
Сервис слушает 127.0.0.1:8080. Задачи создаются только локально. Пользователи, имеющие
доступ к самому VPS, могут обращаться к API без пароля.

## Установка из GitHub по SSH

На Debian 13 x86_64 выполните от обычного пользователя ruccola. Удалённый репозиторий
должен содержать актуальную версию приложения. Ключу на сервере достаточно доступа на чтение.

```bash
sudo apt-get update
sudo apt-get install -y git openssh-client ca-certificates curl
git clone --branch main --single-branch git@github.com:ZenSHir0/gluttony.git "$HOME/gluttony"
cd "$HOME/gluttony" && bash deploy/from-git.sh
```

Для обновления после публикации нового коммита выполните

```bash
cd "$HOME/gluttony" && git pull --ff-only origin main && bash deploy/from-git.sh
```

Не запускайте git и Gradle через sudo. Скрипт установит JDK 21, соберёт дистрибутив
с одним рабочим потоком и передаст его установщику. Устанавливайте только проверенные
коммиты, поскольку установщик выполняется с правами root. Перед публикацией запускайте
тесты на рабочей машине. На сервере собирается только дистрибутив, без тестов.
Первичная сборка потребует исходящий доступ к GitHub, Gradle и Maven Central.
Не копируйте токены в репозиторий. Настройки Telegram остаются в /etc/gluttony.

## Установка готового архива без сборки на сервере

В PowerShell из корня проекта замените VPS на адрес или псевдоним вашего обычного SSH-подключения.
Для нестандартного порта добавьте `-P номер` в scp и `-p номер` в ssh.

```powershell
scp rest-api/build/distributions/gluttony-linux-x64.tar.gz ruccola@VPS:~/
ssh ruccola@VPS
```

В SSH-сеансе на VPS выполните команды из домашнего каталога.

```bash
cd ~
release=$(mktemp -d "$HOME/gluttony.XXXXXXXX")
tar -xzf gluttony-linux-x64.tar.gz -C "$release" && sudo bash "$release/deploy/install.sh" install
```

Скрипт ставит Java 21, запускает службу и проверяет /health. Перед установкой он копирует
конфигурацию сайта в новый каталог /var/backups/gluttony.* и печатает его путь.
В существующий server на 127.0.0.1:9443 добавляется include только для /d/.
Настройки Xray, порты 443 и 8443, сертификаты и DNS остаются прежними.
Скрипт проверяет nginx -t и внутренний HTTPS-маршрут. При ошибке проверки
он восстанавливает конфигурацию сайта. Это не откатывает Java и само приложение.
Проверяйте доступ через внешний 443 отдельно, поскольку он обслуживается Xray.

```bash
systemctl is-active gluttony
curl -fsS http://127.0.0.1:8080/health
curl -I https://ruccola.site/
curl -I https://ruccola.site/d/0000000000000000000000000000000000000000000
```

Последний запрос с заведомо неизвестным токеном должен вернуть 404 и Cache-Control с no-store.
Проверьте с внешнего устройства, что https://ruccola.site/health не отдаёт JSON приложения.
При обновлении повторите установку с новым архивом, предварительно дождавшись завершения загрузок.
Перезапуск сбрасывает очередь и все ссылки. Логи доступны через
`sudo journalctl -u gluttony -n 100 --no-pager`.

## Память и хранение

В unit установлен один воркер, Java heap до 256 МиБ и общий предел 800 МиБ
для приложения и дочерних процессов. Файлы хранятся на диске в /var/cache/gluttony,
так как /tmp на этом VPS находится в RAM. После аварийного завершения проверьте
свободное место на диске. По умолчанию результат доступен один час с момента готовности.

## Telegram по желанию

Создайте отдельного бота командой /newbot у https://t.me/BotFather.
Используйте один экземпляр с long polling без webhook. Не передавайте токен
в чат, аргументы команд или репозиторий. На сервере откройте файл редактором
и вставьте в него только токен одной строкой.

```sh
sudo install -d -m 700 /etc/gluttony
sudo touch /etc/gluttony/telegram.token
sudo chmod 600 /etc/gluttony/telegram.token
sudoedit /etc/gluttony/telegram.token
sudo install -D -m 644 /opt/gluttony/deploy/telegram.conf /etc/systemd/system/gluttony.service.d/telegram.conf
sudo systemctl daemon-reload
sudo systemctl restart gluttony
```

По умолчанию Telegram-бот открыт для всех пользователей в личных чатах.
Группы и другие боты игнорируются. Старый GLUTTONY_TELEGRAM_OWNER сам по себе
доступ не ограничивает. Для приватного режима укажите GLUTTONY_TELEGRAM_OPEN=false
и GLUTTONY_TELEGRAM_OWNER с вашим числовым ID из /id. Без владельца в приватном
режиме доступна только /id. Пример открытого режима в /etc/gluttony/gluttony.env

```ini
GLUTTONY_TELEGRAM_OPEN=true
GLUTTONY_WORKERS=1
GLUTTONY_TTL=1h
```

Примените настройки командой `sudo systemctl restart gluttony`. Проверьте /start.
Отправьте боту ссылку. Фото и видео придут по одному или альбомами до 10 вложений.
Для YouTube можно поставить /mp3 или /mp4 перед ссылкой. Бот не отправляет архивы и JSON. Поддерживаемые ссылки и ограничения описаны в ../API.md.
Открытый режим допускает 2 ожидающих запроса на чат, 16 разных активных задач
и 512 ожидающих получателей суммарно. При переполнении повторите запрос позже.
Лимит сообщений на чат допускает 6 сразу, затем восстанавливает одно за 2 секунды.
Одинаковые ссылки и форматы используют общую задачу и повторно используют file_id
Telegram до 5 минут после доставки, пока результат доступен. Для Instagram параметры
расшаривания игнорируются. При перезапуске очередь,
результаты и ожидание отправки теряются. Статус API доступен через /health.

## Тексты и кнопки Telegram

/start и /menu открывают главное меню, /help показывает инструкцию.
В проекте весь текст хранится в `core-api/src/main/resources/bot-messages.properties`.
На сервере установщик обновляет образец и сохраняет ваши настройки.
Для первой настройки скопируйте образец и откройте его в редакторе.

```sh
cd /opt/gluttony
sudo cp -n bot-messages.properties.example bot-messages.properties
sudo nano bot-messages.properties
sudo systemctl restart gluttony
```

Можно оставить только изменённые строки. Остальные загрузятся из JAR.
Сохраняйте в UTF-8. Для переноса строки используйте `\n`. Шаблоны в фигурных
скобках подставляются при отправке. Служба читает файл при запуске.
Перезапуск очищает очередь, поэтому дождитесь завершения активных задач.
Отправьте /menu, чтобы увидеть изменения.

Для добавления страницы впишите её имя в `menu.rows` и добавьте три строки.
Имена состоят из латинских строчных букв, цифр, дефиса или подчёркивания
и содержат до 48 знаков. Запятая разделяет кнопки, точка с запятой разделяет ряды.

```properties
menu.rows=video,photo;audio,sites;help,about
menu.about.button=👋 О боте
menu.about.title=О Gluttony
menu.about.body=Здесь можно написать свой текст.
```

## Диагностика yt-dlp

В ответе /health поле status описывает запуск API. Поле ytDlpStartup показывает
результат проверки yt-dlp при старте. При FAILED приложение продолжает работать,
но задачи, использующие yt-dlp, могут завершаться ошибкой. Для просмотра причины
выполните на VPS следующие команды.

```sh
curl -fsS http://127.0.0.1:8080/health
sudo journalctl -u gluttony -b --no-pager -g 'yt-dlp startup|PYI-|Traceback|Permission denied' -n 40
```

Для просмотра ошибок SoundCloud в реальном времени запустите команду и повторите запрос.

```sh
sudo journalctl -u gluttony -f -o cat -g 'extractor=SoundCloudExtractor'
```

В строке задачи указаны её ID, экстрактор и код ошибки. Для сбоя процесса yt-dlp
добавляются этап (lookup или download), код выхода exit и причина reason.
Например, HTTP_403 означает отказ сервера, DNS_FAILED — ошибку разрешения имени.
UNCLASSIFIED означает, что известный шаблон ошибки не найден. Приложение анализирует
последние 8 КиБ stderr в памяти и не пишет исходный вывод yt-dlp в журнал.

Для временной распаковки утилит используется приватный /tmp службы.
Рабочие файлы задач и кэш остаются на диске в /var/cache/gluttony.

## Крупные файлы

Для одиночных MP3 и MP4 больше 50 000 000 байт или при ошибке загрузки в Telegram бот отправит
кнопку «Скачать». Ссылка открывается без авторизации. Не пересылайте её посторонним.
Доступ до окончания срока можно повторить и возобновить через HTTP Range.
Полное описание API находится в /opt/gluttony/API.md.

## Отключение

Остановите приложение командой `sudo systemctl disable --now gluttony`.
Удалите только строку `include /etc/nginx/snippets/gluttony-downloads.conf;` из
/etc/nginx/sites-available/ruccola через sudoedit. Проверьте конфигурацию и примените её
командой `sudo /usr/sbin/nginx -t && sudo systemctl reload nginx`.
