import json
import os
import sqlite3
import time
from datetime import datetime, timedelta, timezone
from getpass import getpass
from http.cookiejar import CookieJar
from urllib.parse import urlencode
from urllib.request import HTTPCookieProcessor, Request, build_opener, urlopen
from urllib.error import HTTPError, URLError

from lxml import html

SITE = "http://rsp.iseu.by/Raspisanie/TimeTable/umu.aspx"
DEFAULT = "А61МФ1"
MENU = {"keyboard": [["Сегодня", "Завтра"], ["На неделю", "Следующая неделя"], ["Группа"]], "resize_keyboard": True}
DAYS = "Понедельник Вторник Среда Четверг Пятница Суббота Воскресенье".split()


class SourceError(Exception):
    pass


def words(node):
    return " ".join(" ".join(node.itertext()).split())


def options(page, key):
    nodes = page.xpath('//select[@name=$key]/option', key=key)
    if not nodes:
        raise SourceError("Сайт не прислал список для выбора расписания.")
    return {words(node): node.get("value", words(node)) for node in nodes}


class Schedule:
    def __init__(self):
        self.client = build_opener(HTTPCookieProcessor(CookieJar()))
        self.load()
        for key, value in [("ddlFac", "2"), ("ddlDep", "2"), ("ddlCourse", "1")]:
            self.choose(key, value)

    def load(self, fields=None):
        data = urlencode(fields).encode() if fields is not None else None
        with self.client.open(SITE, data=data, timeout=20) as response:
            raw = response.read()
            encoding = response.headers.get_content_charset()
        self.page = html.fromstring(raw, parser=html.HTMLParser(encoding=encoding))

    def submit(self, changes):
        forms = self.page.xpath('//form[@id="form1"]')
        if not forms:
            raise SourceError("На сайте не найдена форма расписания.")
        fields = dict(forms[0].form_values())
        fields.update(changes)
        self.load(fields)

    def choose(self, key, value):
        if value not in options(self.page, key).values():
            raise SourceError("Выбранный вариант больше не доступен на сайте.")
        if self.page.get_element_by_id(key).value != value:
            self.submit({key: value, "__EVENTTARGET": key, "__EVENTARGUMENT": ""})
        if self.page.get_element_by_id(key).value != value:
            raise SourceError("Сайт не подтвердил выбор расписания.")

    def week(self, group, monday):
        groups = options(self.page, "ddlGroup")
        weeks_key = monday.strftime("%d.%m.%Y")
        if group not in groups:
            raise SourceError("Группа отсутствует в списке сайта. Нажми «Группа».")
        self.choose("ddlGroup", groups[group])
        weeks = options(self.page, "ddlWeek")
        if weeks_key not in weeks:
            raise SourceError("На сайте пока нет выбранной недели.")
        self.choose("ddlWeek", weeks[weeks_key])
        self.submit({"ShowTT": "Показать", "__EVENTTARGET": "", "__EVENTARGUMENT": ""})
        if self.page.get_element_by_id("ddlGroup").value != groups[group]:
            raise SourceError("Сайт вернул другую группу.")
        return read_days(self.page)


def read_days(page):
    result = {}
    date = None
    for row in page.xpath('//table[@id="TT"]//tr'):
        cells = {name: cell for cell in row.xpath("./td") for name in cell.get("class", "").split()}
        if "cell-header" in cells:
            continue
        if "cell-date" in cells:
            labels = cells["cell-date"].xpath('.//span[@class="date"]')
            if not labels:
                raise SourceError("Изменился формат даты на сайте.")
            date = datetime.strptime(words(labels[0]), "%d.%m.%Y").date()
            result[date] = []
        if "cell-discipline" in cells and date is not None:
            details = [words(cells[k]) for k in ("cell-time", "cell-discipline", "cell-subgroup", "cell-auditory", "cell-staff") if k in cells]
            result[date].append(" · ".join(x for x in details if x and x.rstrip(", ") != "ауд."))
    if not result:
        raise SourceError("Сайт пока не показал таблицу с датами.")
    return result


